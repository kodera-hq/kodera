import Foundation
import XCTest
import KoderaClient
import KoderaDomain
@testable import KoderaAuth

/// A scripted backend: no browser, no network.
private actor FakeBackend: AuthorizationBackend {
    /// Authorization and revocation, in the order the service asked for them.
    enum Call: Equatable, Sendable {
        case authorize
        case revoke(StoredGrant)
    }

    var authorizeResult: Result<StoredGrant, BackendFailure>
    var refreshResults: [Result<FreshToken, BackendFailure>] = []
    private(set) var prompts: [AuthPrompt?] = []
    private(set) var authorized: [AdmittedIssuer] = []
    private(set) var refreshes: [(StoredGrant, Bool)] = []
    private(set) var revoked: [StoredGrant] = []
    private(set) var calls: [Call] = []
    /// What the observed store held each time the browser opened; recorded only when a store is observed.
    private(set) var storeAtAuthorize: [Data?] = []
    private let observed: (any TokenStore)?

    init(authorize: Result<StoredGrant, BackendFailure>, observing store: (any TokenStore)? = nil) {
        authorizeResult = authorize
        observed = store
    }

    func script(refresh: [Result<FreshToken, BackendFailure>]) { refreshResults = refresh }
    func script(authorize: Result<StoredGrant, BackendFailure>) { authorizeResult = authorize }

    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure)
        -> StoredGrant {
        authorized.append(issuer)
        calls.append(.authorize)
        if let observed { storeAtAuthorize.append(try? observed.load()) }
        return try authorizeResult.get()
    }

    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?) async throws(BackendFailure) -> StoredGrant {
        prompts.append(prompt)
        return try await authorize(issuer: issuer, configuration: configuration)
    }

    func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
        refreshes.append((grant, forceRefresh))
        guard !refreshResults.isEmpty else { throw .protocolViolation }
        return try refreshResults.removeFirst().get()
    }

    func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {
        revoked.append(grant)
        calls.append(.revoke(grant))
    }
}

private final class FailingStore: TokenStore, @unchecked Sendable {
    func load() throws(TokenStoreFailure) -> Data? { throw .keychain(-25_300) }
    func save(_ data: Data) throws(TokenStoreFailure) { throw .keychain(-34_018) }
    func wipe() throws(TokenStoreFailure) {}
}

/// Keeps what it is given and cannot delete it, like a Keychain item a failed delete left behind.
private final class StuckStore: TokenStore, @unchecked Sendable {
    private let lock = NSLock()
    private var data: Data?
    private(set) var wipes = 0
    func load() throws(TokenStoreFailure) -> Data? { lock.withLock { data } }
    func save(_ data: Data) throws(TokenStoreFailure) { lock.withLock { self.data = data } }
    func wipe() throws(TokenStoreFailure) {
        lock.withLock { wipes += 1 }
        throw .keychain(-25_244)
    }
}

/// Holds a session it cannot delete.
private final class UndeletableStore: TokenStore, @unchecked Sendable {
    func load() throws(TokenStoreFailure) -> Data? { Data("left by a previous install".utf8) }
    func save(_ data: Data) throws(TokenStoreFailure) {}
    func wipe() throws(TokenStoreFailure) { throw .keychain(-25_244) }
}

final class KoderaSignInServiceTests: XCTestCase {
    private static let issuer = "https://auth.kodera.test/realms/acme-sa"
    private static let grant = StoredGrant(issuer: issuer, archive: Data("grant-1".utf8))
    private static let rotated = StoredGrant(issuer: issuer, archive: Data("grant-2".utf8))

    private func configuration(loopback: LoopbackPolicy = .refuse,
                               origins: Set<String> = ["https://auth.kodera.test"]) throws -> SignInConfiguration {
        try SignInConfiguration(clientID: "kodera-ios", admittedIssuerOrigins: origins, loopback: loopback)
    }

    private func signedIn(_ backend: FakeBackend, store: InMemoryTokenStore = InMemoryTokenStore())
        async throws -> KoderaSignInService {
        let service = KoderaSignInService(configuration: try configuration(), store: store, backend: backend)
        let session = try await service.signIn(issuer: Self.issuer)
        XCTAssertEqual(session, Session(issuer: Self.issuer, realm: "acme-sa"))
        return service
    }

    func testCreatePromptAndDefaultReachBackend() async throws {
        let backend = FakeBackend(authorize: .success(Self.grant))
        let service = KoderaSignInService(configuration: try configuration(), store: InMemoryTokenStore(), backend: backend)
        _ = try await service.signIn(issuer: Self.issuer, prompt: .create)
        _ = try await service.signIn(issuer: Self.issuer, prompt: nil)
        _ = try await service.signIn(issuer: Self.issuer)
        let prompts = await backend.prompts
        XCTAssertEqual(prompts, [.create, nil, nil])
    }

    // MARK: trust

    func testUntrustedIssuerNeverReachesTheBackend() async throws {
        let backend = FakeBackend(authorize: .success(Self.grant))
        let store = InMemoryTokenStore()
        let service = KoderaSignInService(configuration: try configuration(), store: store, backend: backend)
        for issuer in ["https://evil.test/realms/acme-sa", "https://auth.kodera.test:8443/realms/acme-sa",
                       "http://auth.kodera.test/realms/acme-sa", "https://auth.kodera.test/realms/acme-sa/x"] {
            do {
                _ = try await service.signIn(issuer: issuer)
                XCTFail(issuer)
            } catch { XCTAssertEqual(error, .untrustedIssuer, issuer) }
        }
        let authorized = await backend.authorized
        XCTAssertTrue(authorized.isEmpty)
        XCTAssertNil(try store.load())
    }

    func testLoopbackIssuerNeedsTheDevelopmentPolicy() async throws {
        XCTAssertThrowsError(try configuration(loopback: .refuse, origins: ["http://localhost:8080"])) {
            XCTAssertEqual($0 as? SignInFailure, .notConfigured)
        }
        let backend = FakeBackend(authorize: .success(
            StoredGrant(issuer: "http://localhost:8080/realms/kodera-dev", archive: Data("g".utf8))))
        let service = KoderaSignInService(
            configuration: try configuration(loopback: .admitForDevelopment, origins: ["http://localhost:8080"]),
            store: InMemoryTokenStore(), backend: backend)
        let session = try await service.signIn(issuer: "http://localhost:8080/realms/kodera-dev")
        XCTAssertEqual(session.realm, "kodera-dev")
    }

    func testOfflineAccessIsRequestedOnlyWhenTheBuildEnablesIt() throws {
        XCTAssertEqual(try configuration().scopes, ["openid"], "off by default")
        let offline = try SignInConfiguration(clientID: "kodera-ios", admittedIssuerOrigins: ["https://auth.kodera.test"],
                                              loopback: .refuse, offlineAccess: true)
        XCTAssertEqual(offline.scopes, ["openid", "offline_access"])
    }

    func testConfigurationRefusesAnEmptyOrUnprintableClient() {
        for client in ["", "kodera ios", "kodera-ios\n", String(repeating: "a", count: 129)] {
            XCTAssertThrowsError(try SignInConfiguration(clientID: client,
                admittedIssuerOrigins: ["https://auth.kodera.test"], loopback: .refuse), client)
        }
        XCTAssertThrowsError(try SignInConfiguration(clientID: "kodera-ios", admittedIssuerOrigins: [], loopback: .refuse))
    }

    // MARK: sign-in and persistence

    func testSignInPersistsAndRestoresAcrossLaunches() async throws {
        let store = InMemoryTokenStore()
        _ = try await signedIn(FakeBackend(authorize: .success(Self.grant)), store: store)
        XCTAssertNotNil(try store.load())
        let relaunched = KoderaSignInService(configuration: try configuration(), store: store,
            backend: FakeBackend(authorize: .failure(.unavailable)))
        let restored = await relaunched.restore()
        XCTAssertEqual(restored, Session(issuer: Self.issuer, realm: "acme-sa"))
    }

    func testBackendFailuresMapToSafeOutcomesAndPersistNothing() async throws {
        for (failure, expected) in [(BackendFailure.cancelled, SignInFailure.cancelled),
                                    (.unavailable, .identityUnavailable), (.refused, .refused),
                                    (.protocolViolation, .refused)] {
            let store = InMemoryTokenStore()
            let service = KoderaSignInService(configuration: try configuration(), store: store,
                backend: FakeBackend(authorize: .failure(failure)))
            do {
                _ = try await service.signIn(issuer: Self.issuer)
                XCTFail("\(failure)")
            } catch { XCTAssertEqual(error, expected) }
            XCTAssertNil(try store.load())
        }
    }

    /// Only an explicit sign-out revokes: Keycloak's revocation ends the member's sessions for this client
    /// on every device. A grant for another issuer is dropped with the refusal.
    func testGrantForAnotherIssuerIsRefusedAndNotRevoked() async throws {
        let other = StoredGrant(issuer: "https://auth.kodera.test/realms/other-org", archive: Data("g".utf8))
        let backend = FakeBackend(authorize: .success(other))
        let store = InMemoryTokenStore()
        let service = KoderaSignInService(configuration: try configuration(), store: store, backend: backend)
        do { _ = try await service.signIn(issuer: Self.issuer); XCTFail() }
        catch { XCTAssertEqual(error, .refused) }
        XCTAssertNil(try store.load())
        let calls = await backend.calls
        XCTAssertEqual(calls, [.authorize], "dropped, never revoked")
    }

    /// A grant a new sign-in replaces is wiped before the browser opens, and never revoked: revoking it
    /// would end the member's sessions for this client on every device, the new one included.
    func testASignInThatReplacesAGrantDropsTheOldOneWithoutRevoking() async throws {
        let store = InMemoryTokenStore()
        let backend = FakeBackend(authorize: .success(Self.grant), observing: store)
        let service = try await signedIn(backend, store: store)
        XCTAssertNotNil(try store.load())
        await backend.script(authorize: .success(Self.rotated))
        _ = try await service.signIn(issuer: Self.issuer)
        let calls = await backend.calls
        XCTAssertEqual(calls, [.authorize, .authorize], "a sign-in revoked something")
        let atAuthorize = await backend.storeAtAuthorize
        XCTAssertEqual(atAuthorize, [nil, nil], "the browser opened while the Keychain still held the old grant")
        let stored = try XCTUnwrap(try store.load())
        XCTAssertTrue(String(decoding: stored, as: UTF8.self).contains(Self.rotated.archive.base64EncodedString()))
        let restored = await service.restore()
        XCTAssertEqual(restored, Session(issuer: Self.issuer, realm: "acme-sa"))
    }

    /// A stored copy a failed wipe left is dropped by the next sign-in, not revoked again: the one
    /// revocation is the explicit sign-out's.
    func testASignInDropsTheCopyAFailedWipeLeftWithoutRevoking() async throws {
        let store = StuckStore()
        let backend = FakeBackend(authorize: .success(Self.grant))
        let service = KoderaSignInService(configuration: try configuration(), store: store, backend: backend)
        _ = try await service.signIn(issuer: Self.issuer)
        do { try await service.signOut(); XCTFail("the wipe failed") } catch {}
        await backend.script(authorize: .success(Self.rotated))
        _ = try await service.signIn(issuer: Self.issuer)
        let calls = await backend.calls
        XCTAssertEqual(calls, [.authorize, .revoke(Self.grant), .authorize], "only the sign-out revokes")
        let restored = await service.restore()
        XCTAssertEqual(restored, Session(issuer: Self.issuer, realm: "acme-sa"))
    }

    /// The held grant is dropped before the browser opens, so a sign-in that fails afterwards leaves
    /// nothing: the old grant is not brought back, and nothing is revoked.
    func testASignInThatFailsAfterDroppingTheHeldGrantLeavesNothing() async throws {
        for failure in [BackendFailure.cancelled, .unavailable, .refused, .protocolViolation] {
            let store = InMemoryTokenStore()
            let backend = FakeBackend(authorize: .success(Self.grant))
            let service = try await signedIn(backend, store: store)
            await backend.script(authorize: .failure(failure))
            do {
                let session = try await service.signIn(issuer: Self.issuer)
                XCTFail("\(failure) signed in: \(session)")
            } catch {}
            let calls = await backend.calls
            XCTAssertEqual(calls, [.authorize, .authorize], "\(failure)")
            XCTAssertNil(try store.load(), "\(failure): the dropped grant was kept")
            let restored = await service.restore()
            XCTAssertNil(restored, "\(failure): the dropped grant was restored")
            do {
                let token = try await service.freshAccessToken()
                XCTFail("\(failure): a token from the dropped grant: \(token)")
            } catch { XCTAssertEqual(error, .signedOut, "\(failure)") }
        }
    }

    func testUnwritableKeychainKeepsNothingAndRevokesNothing() async throws {
        let backend = FakeBackend(authorize: .success(Self.grant))
        let service = KoderaSignInService(configuration: try configuration(), store: FailingStore(), backend: backend)
        do { _ = try await service.signIn(issuer: Self.issuer); XCTFail() }
        catch { XCTAssertEqual(error, .storage) }
        let revoked = await backend.revoked
        XCTAssertTrue(revoked.isEmpty, "dropped, never revoked")
        do { _ = try await service.freshAccessToken(); XCTFail() }
        catch { XCTAssertEqual(error, .signedOut) }
    }

    func testCorruptOrNoLongerAdmittedStateIsWipedOnRestore() async throws {
        let corrupt = InMemoryTokenStore(Data("not json".utf8))
        let first = KoderaSignInService(configuration: try configuration(), store: corrupt,
            backend: FakeBackend(authorize: .failure(.unavailable)))
        let none = await first.restore()
        XCTAssertNil(none)
        XCTAssertNil(try corrupt.load())

        let store = InMemoryTokenStore()
        _ = try await signedIn(FakeBackend(authorize: .success(Self.grant)), store: store)
        let narrowed = KoderaSignInService(
            configuration: try configuration(origins: ["https://other-auth.kodera.test"]), store: store,
            backend: FakeBackend(authorize: .failure(.unavailable)))
        let restored = await narrowed.restore()
        XCTAssertNil(restored)
        XCTAssertNil(try store.load())
    }

    // MARK: tokens

    func testFreshTokenPersistsARotatedGrant() async throws {
        let backend = FakeBackend(authorize: .success(Self.grant))
        let store = InMemoryTokenStore()
        let service = try await signedIn(backend, store: store)
        await backend.script(refresh: [.success(FreshToken(accessToken: "access-2", grant: Self.rotated)),
                                       .success(FreshToken(accessToken: "access-3", grant: Self.rotated))])
        let first = try await service.freshAccessToken()
        XCTAssertEqual(first, "access-2")
        let forced = try await service.accessToken(forceRefresh: true)
        XCTAssertEqual(forced.value, "access-3")
        let refreshes = await backend.refreshes
        XCTAssertEqual(refreshes.map(\.1), [false, true])
        XCTAssertEqual(refreshes.last?.0, Self.rotated, "the rotated grant is the one used next")
        let stored = try XCTUnwrap(try store.load())
        XCTAssertTrue(String(decoding: stored, as: UTF8.self).contains(Self.rotated.archive.base64EncodedString()))
    }

    func testRefusedRefreshSignsOutAndWipes() async throws {
        let backend = FakeBackend(authorize: .success(Self.grant))
        let store = InMemoryTokenStore()
        let service = try await signedIn(backend, store: store)
        await backend.script(refresh: [.failure(.refused)])
        do { _ = try await service.accessToken(forceRefresh: true); XCTFail() }
        catch { XCTAssertEqual(error, .signedOut) }
        XCTAssertNil(try store.load())
        let restored = await service.restore()
        XCTAssertNil(restored)
        do { _ = try await service.freshAccessToken(); XCTFail() }
        catch { XCTAssertEqual(error, .signedOut) }
        let refreshes = await backend.refreshes
        XCTAssertEqual(refreshes.count, 1, "no grant left to refresh")
        let revoked = await backend.revoked
        XCTAssertTrue(revoked.isEmpty, "a refused refresh drops the grant, never revokes it")
    }

    func testUnreachableProviderKeepsTheSession() async throws {
        let backend = FakeBackend(authorize: .success(Self.grant))
        let store = InMemoryTokenStore()
        let service = try await signedIn(backend, store: store)
        await backend.script(refresh: [.failure(.unavailable)])
        do { _ = try await service.freshAccessToken(); XCTFail() }
        catch { XCTAssertEqual(error, .unavailable) }
        XCTAssertNotNil(try store.load())
        let restored = await service.restore()
        XCTAssertNotNil(restored)
    }

    func testConcurrentRefreshesRunOneAtATime() async throws {
        let backend = FakeBackend(authorize: .success(Self.grant))
        let service = try await signedIn(backend)
        await backend.script(refresh: [.success(FreshToken(accessToken: "a", grant: Self.rotated)),
                                       .success(FreshToken(accessToken: "b", grant: Self.rotated))])
        async let one = service.accessToken(forceRefresh: true)
        async let two = service.accessToken(forceRefresh: true)
        let tokens = try await [one, two]
        XCTAssertEqual(Set(tokens.map(\.value)), ["a", "b"])
        let refreshes = await backend.refreshes
        // The second refresh starts from the grant the first one rotated to.
        XCTAssertEqual(refreshes.map(\.0), [Self.grant, Self.rotated])
    }

    // MARK: launch

    private func storedSession() async throws -> InMemoryTokenStore {
        let store = InMemoryTokenStore()
        _ = try await signedIn(FakeBackend(authorize: .success(Self.grant)), store: store)
        return store
    }

    func testResumeRefreshesSilentlyOnLaunch() async throws {
        let store = try await storedSession()
        let backend = FakeBackend(authorize: .failure(.unavailable))
        await backend.script(refresh: [.success(FreshToken(accessToken: "access-2", grant: Self.rotated))])
        let relaunched = KoderaSignInService(configuration: try configuration(), store: store, backend: backend)
        let session = try await relaunched.resume()
        XCTAssertEqual(session, Session(issuer: Self.issuer, realm: "acme-sa"))
        let refreshes = await backend.refreshes
        XCTAssertEqual(refreshes.map(\.1), [true], "one forced refresh")
        XCTAssertEqual(refreshes.first?.0, Self.grant)
        let stored = try XCTUnwrap(try store.load())
        XCTAssertTrue(String(decoding: stored, as: UTF8.self).contains(Self.rotated.archive.base64EncodedString()))
    }

    func testResumeAfterARefusedRefreshPurgesAndReturnsToSignIn() async throws {
        let store = try await storedSession()
        let backend = FakeBackend(authorize: .failure(.unavailable))
        await backend.script(refresh: [.failure(.refused)])
        let relaunched = KoderaSignInService(configuration: try configuration(), store: store, backend: backend)
        let session = try await relaunched.resume()
        XCTAssertNil(session, "revoked, removed or expired: back to sign-in")
        XCTAssertNil(try store.load())
        let restored = await relaunched.restore()
        XCTAssertNil(restored)
    }

    func testResumeKeepsTheSessionWhenTheProviderIsUnreachable() async throws {
        let store = try await storedSession()
        let backend = FakeBackend(authorize: .failure(.unavailable))
        await backend.script(refresh: [.failure(.unavailable)])
        let relaunched = KoderaSignInService(configuration: try configuration(), store: store, backend: backend)
        let session = try await relaunched.resume()
        XCTAssertEqual(session, Session(issuer: Self.issuer, realm: "acme-sa"))
        XCTAssertNotNil(try store.load())
    }

    func testResumeReportsARefusalWhoseWipeFailed() async throws {
        let store = StuckStore()
        let first = KoderaSignInService(configuration: try configuration(), store: store,
                                        backend: FakeBackend(authorize: .success(Self.grant)))
        _ = try await first.signIn(issuer: Self.issuer)
        let backend = FakeBackend(authorize: .failure(.unavailable))
        await backend.script(refresh: [.failure(.refused)])
        let relaunched = KoderaSignInService(configuration: try configuration(), store: store, backend: backend)
        do {
            let session = try await relaunched.resume()
            XCTFail("a refusal whose wipe failed resumed \(String(describing: session))")
        } catch {
            XCTAssertEqual(error, SessionNotWiped())
        }
        let restored = await relaunched.restore()
        XCTAssertNil(restored, "the copy that could not be deleted is never brought back")
    }

    func testResumeWithNothingStoredAsksNothing() async throws {
        let backend = FakeBackend(authorize: .failure(.unavailable))
        let service = KoderaSignInService(configuration: try configuration(), store: InMemoryTokenStore(), backend: backend)
        let session = try await service.resume()
        XCTAssertNil(session)
        let refreshes = await backend.refreshes
        XCTAssertTrue(refreshes.isEmpty)
    }

    // MARK: reinstall

    private func scratchDefaults() throws -> (UserDefaults, String) {
        let name = "io.kodera.app.tests." + UUID().uuidString
        return (try XCTUnwrap(UserDefaults(suiteName: name)), name)
    }

    func testFirstLaunchAfterAnInstallWipesWhatAPreviousInstallLeft() throws {
        let (defaults, name) = try scratchDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = InMemoryTokenStore(Data("left by a previous install".utf8))
        try FirstLaunch.wipeIfNewInstall(store: store, defaults: defaults)
        XCTAssertNil(try store.load())
        XCTAssertTrue(defaults.bool(forKey: FirstLaunch.markerKey))
        try store.save(Data("this install".utf8))
        try FirstLaunch.wipeIfNewInstall(store: store, defaults: defaults)
        XCTAssertEqual(try store.load(), Data("this install".utf8), "a relaunch keeps the session")
    }

    func testAFailedWipeMakesTheNextLaunchWipeFirst() throws {
        let (defaults, name) = try scratchDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = InMemoryTokenStore()
        try FirstLaunch.wipeIfNewInstall(store: store, defaults: defaults)
        try store.save(Data("ended, not deleted".utf8))
        FirstLaunch.requireWipe(defaults: defaults)
        try FirstLaunch.wipeIfNewInstall(store: store, defaults: defaults)
        XCTAssertNil(try store.load())
        XCTAssertTrue(defaults.bool(forKey: FirstLaunch.markerKey))
    }

    func testAFailedFirstLaunchWipeIsReportedAndRetried() throws {
        let (defaults, name) = try scratchDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        XCTAssertThrowsError(try FirstLaunch.wipeIfNewInstall(store: UndeletableStore(), defaults: defaults)) {
            XCTAssertEqual($0 as? TokenStoreFailure, .keychain(-25_244))
        }
        XCTAssertFalse(defaults.bool(forKey: FirstLaunch.markerKey), "the next launch tries again")
    }

    // MARK: sign-out

    func testSignOutWipesThenRevokes() async throws {
        let backend = FakeBackend(authorize: .success(Self.grant))
        let store = InMemoryTokenStore()
        let service = try await signedIn(backend, store: store)
        try await service.signOut()
        XCTAssertNil(try store.load())
        let revoked = await backend.revoked
        XCTAssertEqual(revoked, [Self.grant])
        let restored = await service.restore()
        XCTAssertNil(restored)
        do { _ = try await service.freshAccessToken(); XCTFail() }
        catch { XCTAssertEqual(error, .signedOut) }
        try await service.signOut()
        let revokedAgain = await backend.revoked
        XCTAssertEqual(revokedAgain.count, 1, "nothing left to revoke")
    }

    func testMeClientSignOutGoesThroughTheService() async throws {
        let backend = FakeBackend(authorize: .success(Self.grant))
        let store = InMemoryTokenStore()
        let service = try await signedIn(backend, store: store)
        let provider: any AccessTokenProvider = service
        try await provider.signOut()
        XCTAssertNil(try store.load())
        let revoked = await backend.revoked
        XCTAssertEqual(revoked, [Self.grant], "the explicit sign-out still revokes")
    }

    /// Core's second 401 ends the session on this device only: wiped, never revoked, so the member's
    /// other devices keep their sessions.
    func testCoresSecondRefusalEndsTheSessionLocallyWithoutRevoking() async throws {
        let backend = FakeBackend(authorize: .success(Self.grant))
        let store = InMemoryTokenStore()
        let service = try await signedIn(backend, store: store)
        let provider: any AccessTokenProvider = service
        await backend.script(refresh: [.success(FreshToken(accessToken: "access-2", grant: Self.grant))])
        let served = try await provider.accessToken(forceRefresh: true)
        try await provider.endSessionLocally(servedBy: served.session)
        XCTAssertNil(try store.load())
        let restored = await service.restore()
        XCTAssertNil(restored)
        do { _ = try await service.freshAccessToken(); XCTFail() }
        catch { XCTAssertEqual(error, .signedOut) }
        let calls = await backend.calls
        XCTAssertEqual(calls, [.authorize], "a local end revoked something")

        let stuck = StuckStore()
        let kept = KoderaSignInService(configuration: try configuration(), store: stuck, backend: backend)
        _ = try await kept.signIn(issuer: Self.issuer)
        await backend.script(refresh: [.success(FreshToken(accessToken: "access-3", grant: Self.grant))])
        let keptToken = try await kept.accessToken(forceRefresh: true)
        do {
            try await kept.endSessionLocally(servedBy: keptToken.session)
            XCTFail("a failed wipe reported as a clean end")
        } catch { XCTAssertEqual(error, SessionNotWiped()) }
        let restoredStuck = await kept.restore()
        XCTAssertNil(restoredStuck, "the copy that could not be deleted is never brought back")
        let revoked = await backend.revoked
        XCTAssertTrue(revoked.isEmpty)
    }

    /// Core's second 401 can arrive after the session that served its token ended and a new one began
    /// (a sign-out, then a sign-in). It belongs to the old session, and leaves the new one alone; a 401
    /// for a token the current session served still ends it.
    func testAStaleSecondRefusalLeavesTheSessionThatReplacedItAlone() async throws {
        let backend = FakeBackend(authorize: .success(Self.grant))
        let store = InMemoryTokenStore()
        let service = try await signedIn(backend, store: store)
        await backend.script(refresh: [.success(FreshToken(accessToken: "access-old", grant: Self.grant))])
        let stale = try await service.accessToken(forceRefresh: true)
        try await service.signOut()
        await backend.script(authorize: .success(Self.rotated))
        _ = try await service.signIn(issuer: Self.issuer)

        try await service.endSessionLocally(servedBy: stale.session)
        let stored = try XCTUnwrap(try store.load(), "a stale refusal wiped the session that replaced it")
        XCTAssertTrue(String(decoding: stored, as: UTF8.self).contains(Self.rotated.archive.base64EncodedString()))
        let restored = await service.restore()
        XCTAssertEqual(restored, Session(issuer: Self.issuer, realm: "acme-sa"))

        await backend.script(refresh: [.success(FreshToken(accessToken: "access-new", grant: Self.rotated))])
        let current = try await service.accessToken(forceRefresh: true)
        XCTAssertNotEqual(current.session, stale.session)
        try await service.endSessionLocally(servedBy: current.session)
        XCTAssertNil(try store.load(), "a refusal for the current session's own token did not end it")
        let calls = await backend.calls
        XCTAssertEqual(calls, [.authorize, .revoke(Self.grant), .authorize], "only the sign-out revokes")
    }

    /// A sign-in drops the grant it replaces before the browser opens. When that wipe fails and the
    /// sign-in then fails too, nothing overwrote the old copy, so the sign-in says so: the app then makes
    /// the next launch wipe it rather than restore an abandoned session.
    func testASignInThatCannotDeleteTheGrantItReplacedReportsIt() async throws {
        for failure in [BackendFailure.cancelled, .unavailable, .refused] {
            let store = StuckStore()
            let backend = FakeBackend(authorize: .success(Self.grant))
            let service = KoderaSignInService(configuration: try configuration(), store: store, backend: backend)
            _ = try await service.signIn(issuer: Self.issuer)
            await backend.script(authorize: .failure(failure))
            do {
                let session = try await service.signIn(issuer: Self.issuer)
                XCTFail("\(failure) signed in: \(session)")
            } catch {
                XCTAssertEqual(error, .sessionNotWiped, "\(failure): the abandoned copy went unreported")
            }
            XCTAssertNotNil(try store.load(), "\(failure): the store really kept it")
            let restored = await service.restore()
            XCTAssertNil(restored, "\(failure): the abandoned copy was restored")
            let revoked = await backend.revoked
            XCTAssertTrue(revoked.isEmpty, "\(failure): a replaced grant was revoked")
        }

        // The same failure with a Keychain that deletes is the failure itself: nothing was left behind.
        let store = InMemoryTokenStore()
        let backend = FakeBackend(authorize: .success(Self.grant))
        let service = try await signedIn(backend, store: store)
        await backend.script(authorize: .failure(.cancelled))
        do { _ = try await service.signIn(issuer: Self.issuer); XCTFail() }
        catch { XCTAssertEqual(error, .cancelled) }
    }

    /// A sign-out whose wipe fails says so. The session is over in memory, the provider is still asked to
    /// revoke, and the copy left behind is never restored.
    func testASignOutThatCannotWipeReportsIt() async throws {
        let store = StuckStore()
        let backend = FakeBackend(authorize: .success(Self.grant))
        let service = KoderaSignInService(configuration: try configuration(), store: store, backend: backend)
        _ = try await service.signIn(issuer: Self.issuer)
        do {
            try await service.signOut()
            XCTFail("a failed wipe reported as a clean sign-out")
        } catch {
            XCTAssertEqual(error, SessionNotWiped())
        }
        XCTAssertNotNil(try store.load(), "the store really kept it")
        let revoked = await backend.revoked
        XCTAssertEqual(revoked, [Self.grant])
        let restored = await service.restore()
        XCTAssertNil(restored)
        do { _ = try await service.freshAccessToken(); XCTFail() }
        catch { XCTAssertEqual(error, .signedOut) }
        XCTAssertGreaterThanOrEqual(store.wipes, 2, "restore tried the wipe again")
    }

    func testARefusedRefreshThatCannotWipeReportsIt() async throws {
        let store = StuckStore()
        let backend = FakeBackend(authorize: .success(Self.grant))
        let service = KoderaSignInService(configuration: try configuration(), store: store, backend: backend)
        _ = try await service.signIn(issuer: Self.issuer)
        await backend.script(refresh: [.failure(.refused)])
        do { _ = try await service.accessToken(forceRefresh: true); XCTFail() }
        catch { XCTAssertEqual(error, .signedOutNotWiped) }
        let restored = await service.restore()
        XCTAssertNil(restored)
    }
}

// MARK: - Cancel (p0-entry R3)

/// Counts every write, so a test can prove a cancelled attempt wrote nothing.
private final class CountingStore: TokenStore, @unchecked Sendable {
    private let lock = NSLock()
    private var data: Data?
    private var saveCount = 0
    private var wipeCount = 0
    private var failingWipes = 0
    init(_ data: Data? = nil) { self.data = data }
    var saves: Int { lock.withLock { saveCount } }
    var wipes: Int { lock.withLock { wipeCount } }
    var bytes: Data? { lock.withLock { data } }
    func failWipes(_ count: Int) { lock.withLock { failingWipes = count } }
    func load() throws(TokenStoreFailure) -> Data? { lock.withLock { data } }
    func save(_ data: Data) throws(TokenStoreFailure) { lock.withLock { saveCount += 1; self.data = data } }
    func wipe() throws(TokenStoreFailure) {
        let failed = lock.withLock { () -> Bool in
            wipeCount += 1
            if failingWipes > 0 { failingWipes -= 1; return true }
            data = nil
            return false
        }
        if failed { throw .keychain(-25_244) }
    }
}

/// The AppAuth backend's steps, without a network or a browser: discovery, the browser step and the code
/// exchange, each of which a test can hold, behind the production `BrowserAttemptGate`. A cancel closes the
/// open sheet, which then answers cancelled, as AppAuth does.
@MainActor
private final class SteppedBackend: AuthorizationBackend {
    enum Step: Hashable { case discovery, browser, exchange, revocation }

    private let gate = BrowserAttemptGate()
    private let grant: StoredGrant
    private var holding: Set<Step>
    private var parked: [Step: CheckedContinuation<Void, Never>] = [:]
    private(set) var reached: [Step: XCTestExpectation] = [:]
    /// Sheets presented, and sheets a cancel closed.
    private(set) var opens = 0
    private(set) var closes = 0
    private(set) var authorizations = 0
    /// Runs immediately before the grant is returned to the service.
    var beforeReturning: (@MainActor () async -> Void)?

    init(grant: StoredGrant, holding: Set<Step> = []) {
        self.grant = grant
        self.holding = holding
        for step in [Step.discovery, .browser, .exchange, .revocation] {
            let expectation = XCTestExpectation(description: "\(step) reached")
            expectation.assertForOverFulfill = false
            reached[step] = expectation
        }
    }

    func hold(_ step: Step) { holding.insert(step) }

    func release(_ step: Step) {
        holding.remove(step)
        parked.removeValue(forKey: step)?.resume()
    }

    private func pass(_ step: Step) async {
        reached[step]?.fulfill()
        guard holding.contains(step) else { return }
        await withCheckedContinuation { parked[step] = $0 }
    }

    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure)
        -> StoredGrant {
        try await authorize(issuer: issuer, configuration: configuration, prompt: nil, attempt: SignInAttempt())
    }

    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?,
                   attempt: SignInAttempt) async throws(BackendFailure) -> StoredGrant {
        authorizations += 1
        try gate.begin(attempt)
        defer { gate.end(attempt) }
        await pass(.discovery)
        try gate.check(attempt)
        let opened = gate.open(attempt) {
            opens += 1
            return { [weak self] in
                guard let self else { return }
                closes += 1
                release(.browser)
            }
        }
        guard opened else { throw .cancelled }
        await pass(.browser)
        gate.closed(attempt)
        try gate.check(attempt)
        await pass(.exchange)
        try gate.check(attempt)
        await beforeReturning?()
        return grant
    }

    func cancelAuthorization(_ attempt: SignInAttempt) -> Bool {
        gate.cancel(attempt)
    }

    func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
        FreshToken(accessToken: "access", grant: grant)
    }

    func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {
        await pass(.revocation)
    }
}

extension KoderaSignInServiceTests {
    private static let cancelIssuer = "https://auth.kodera.test/realms/acme-sa"
    private static let cancelGrant = StoredGrant(issuer: cancelIssuer, archive: Data("grant-1".utf8))

    private func cancelConfiguration() throws -> SignInConfiguration {
        try SignInConfiguration(clientID: "kodera-ios", admittedIssuerOrigins: ["https://auth.kodera.test"],
                                loopback: .refuse)
    }

    /// The envelope a previous launch left: readable, for an admitted issuer.
    private func storedCopy() throws -> Data {
        let fields: [String: Any] = ["version": 1, "issuer": Self.cancelIssuer,
                                     "state": Data("left".utf8).base64EncodedString()]
        return try JSONSerialization.data(withJSONObject: fields)
    }

    private static func attempt(_ service: KoderaSignInService,
                         _ attempt: SignInAttempt) -> Task<Session, any Error> {
        Task { try await service.signIn(issuer: Self.cancelIssuer, prompt: nil, attempt: attempt) }
    }

    private static func failure(of task: Task<Session, any Error>) async -> SignInFailure? {
        do { _ = try await task.value; return nil } catch { return error as? SignInFailure }
    }

    /// Criterion 3, first case: a cancel that lands just before the grant is returned is caught by the
    /// fence, in the same actor turn as the write. Nothing is written.
    @MainActor
    func testFenceDropsAGrantCancelledJustBeforeItIsStored() async throws {
        let store = CountingStore()
        let backend = SteppedBackend(grant: Self.cancelGrant)
        let service = KoderaSignInService(configuration: try cancelConfiguration(), store: store, backend: backend)
        let ticket = SignInAttempt()
        var answer: Bool?
        backend.beforeReturning = { answer = await service.cancelSignIn(ticket) }
        let failed = await Self.failure(of: Self.attempt(service, ticket))
        XCTAssertEqual(failed, .cancelled)
        XCTAssertEqual(answer, true)
        XCTAssertEqual(store.saves, 0, "the cancelled attempt wrote its grant")
        XCTAssertNil(store.bytes)
        let restored = await service.restore()
        XCTAssertNil(restored)
    }

    /// Criterion 3, second case: once the grant is stored, a cancel answers false, marks nothing, and the
    /// session is kept.
    @MainActor
    func testCancelAfterTheGrantIsStoredAnswersFalseAndKeepsTheSession() async throws {
        let store = CountingStore()
        let backend = SteppedBackend(grant: Self.cancelGrant)
        let service = KoderaSignInService(configuration: try cancelConfiguration(), store: store, backend: backend)
        let ticket = SignInAttempt()
        let session = try await Self.attempt(service, ticket).value
        XCTAssertEqual(session, Session(issuer: Self.cancelIssuer, realm: "acme-sa"))
        let answer = await service.cancelSignIn(ticket)
        XCTAssertFalse(answer)
        XCTAssertEqual(store.saves, 1)
        XCTAssertNotNil(store.bytes)
        let restored = await service.restore()
        XCTAssertEqual(restored, session)
        let token = try await service.freshAccessToken()
        XCTAssertEqual(token, "access")
        // Nothing was marked: the next attempt runs normally.
        _ = try await Self.attempt(service, SignInAttempt()).value
        XCTAssertEqual(store.saves, 2)
    }

    /// Criterion 3, third case: a cancel that comes before the attempt reaches the service answers true;
    /// the attempt is then refused at once, without calling the backend, wiping or writing anything. A
    /// copy held from before the tap is left as it was.
    @MainActor
    func testCancelBeforeTheAttemptReachesTheServiceRefusesIt() async throws {
        let left = try storedCopy()
        let store = CountingStore(left)
        let backend = SteppedBackend(grant: Self.cancelGrant)
        let service = KoderaSignInService(configuration: try cancelConfiguration(), store: store, backend: backend)
        let ticket = SignInAttempt()
        let answer = await service.cancelSignIn(ticket)
        XCTAssertTrue(answer)
        let failed = await Self.failure(of: Self.attempt(service, ticket))
        XCTAssertEqual(failed, .cancelled)
        XCTAssertEqual(backend.authorizations, 0, "the backend was called")
        XCTAssertEqual(backend.opens, 0, "the browser opened")
        XCTAssertEqual(store.saves, 0)
        XCTAssertEqual(store.wipes, 0, "the held copy was wiped")
        XCTAssertEqual(store.bytes, left)
        // The slot is spent: a new attempt runs normally, and the stale cancel does not reach it.
        _ = try await Self.attempt(service, SignInAttempt()).value
        XCTAssertEqual(backend.opens, 1)
        XCTAssertEqual(store.saves, 1)
    }

    /// Criterion 2: a cancel during discovery keeps the browser closed, and the attempt stores nothing.
    /// A leftover copy the attempt replaced was wiped before the backend ran, as before.
    @MainActor
    func testCancelDuringDiscoveryNeverOpensTheBrowser() async throws {
        let store = CountingStore(try storedCopy())
        let backend = SteppedBackend(grant: Self.cancelGrant, holding: [.discovery])
        let service = KoderaSignInService(configuration: try cancelConfiguration(), store: store, backend: backend)
        let ticket = SignInAttempt()
        let running = Self.attempt(service, ticket)
        await fulfillment(of: [try XCTUnwrap(backend.reached[.discovery])], timeout: 5)
        let answer = await service.cancelSignIn(ticket)
        XCTAssertTrue(answer)
        backend.release(.discovery)
        let failed = await Self.failure(of: running)
        XCTAssertEqual(failed, .cancelled)
        XCTAssertEqual(backend.opens, 0, "the browser opened after the cancel")
        XCTAssertEqual(store.saves, 0)
        XCTAssertNil(store.bytes)
    }

    /// Criterion 2: a cancel while the sheet is open closes it, and the attempt stores nothing.
    @MainActor
    func testCancelWhileTheBrowserIsOpenClosesIt() async throws {
        let store = CountingStore()
        let backend = SteppedBackend(grant: Self.cancelGrant, holding: [.browser])
        let service = KoderaSignInService(configuration: try cancelConfiguration(), store: store, backend: backend)
        let ticket = SignInAttempt()
        let running = Self.attempt(service, ticket)
        await fulfillment(of: [try XCTUnwrap(backend.reached[.browser])], timeout: 5)
        XCTAssertEqual(backend.opens, 1)
        let answer = await service.cancelSignIn(ticket)
        XCTAssertTrue(answer)
        XCTAssertEqual(backend.closes, 1, "the open sheet was not closed")
        let failed = await Self.failure(of: running)
        XCTAssertEqual(failed, .cancelled)
        XCTAssertEqual(store.saves, 0)
        XCTAssertNil(store.bytes)
    }

    /// Criterion 2: a cancel during the code exchange drops the tokens it brings.
    @MainActor
    func testCancelDuringTheCodeExchangeDropsTheGrant() async throws {
        let store = CountingStore()
        let backend = SteppedBackend(grant: Self.cancelGrant, holding: [.exchange])
        let service = KoderaSignInService(configuration: try cancelConfiguration(), store: store, backend: backend)
        let ticket = SignInAttempt()
        let running = Self.attempt(service, ticket)
        await fulfillment(of: [try XCTUnwrap(backend.reached[.exchange])], timeout: 5)
        let answer = await service.cancelSignIn(ticket)
        XCTAssertTrue(answer)
        XCTAssertEqual(backend.closes, 0, "the sheet had already answered")
        backend.release(.exchange)
        let failed = await Self.failure(of: running)
        XCTAssertEqual(failed, .cancelled)
        XCTAssertEqual(store.saves, 0)
        XCTAssertNil(store.bytes)
    }

    /// Criterion 2: a cancel while an earlier sign-out's revocation is awaited stops the wait at once, and
    /// the backend is never called for the cancelled attempt.
    @MainActor
    func testCancelWhileARevocationIsAwaitedNeverCallsTheBackend() async throws {
        let store = CountingStore()
        let backend = SteppedBackend(grant: Self.cancelGrant)
        let service = KoderaSignInService(configuration: try cancelConfiguration(), store: store, backend: backend)
        _ = try await Self.attempt(service, SignInAttempt()).value
        backend.hold(.revocation)
        let signingOut = Task { try await service.signOut() }
        await fulfillment(of: [try XCTUnwrap(backend.reached[.revocation])], timeout: 5)
        let savesBefore = store.saves
        let ticket = SignInAttempt()
        let running = Self.attempt(service, ticket)
        var waiting = 0
        for _ in 0..<500 {
            waiting = await service.awaitingRevocation
            if waiting == 1 { break }
            try await Task.sleep(for: .milliseconds(10))
        }
        XCTAssertEqual(waiting, 1, "the sign-in never waited for the revocation")
        let answer = await service.cancelSignIn(ticket)
        XCTAssertTrue(answer)
        let failed = await Self.failure(of: running)
        XCTAssertEqual(failed, .cancelled, "the cancelled attempt kept waiting for the revocation")
        XCTAssertEqual(backend.authorizations, 1, "the backend was called for the cancelled attempt")
        XCTAssertEqual(backend.opens, 1)
        XCTAssertEqual(store.saves, savesBefore)
        XCTAssertNil(store.bytes)
        backend.release(.revocation)
        try await signingOut.value
    }

    /// A late cancel, after the attempt failed on its own, answers true with nothing to do; the next
    /// attempt is not reached by it.
    @MainActor
    func testACancelAfterTheAttemptFailedAnswersTrueAndReachesNothingElse() async throws {
        let store = CountingStore()
        let backend = SteppedBackend(grant: StoredGrant(issuer: "https://auth.kodera.test/realms/other-org",
                                                        archive: Data("g".utf8)))
        let service = KoderaSignInService(configuration: try cancelConfiguration(), store: store, backend: backend)
        let ticket = SignInAttempt()
        let failed = await Self.failure(of: Self.attempt(service, ticket))
        XCTAssertEqual(failed, .refused)
        let answer = await service.cancelSignIn(ticket)
        XCTAssertTrue(answer)
        XCTAssertEqual(store.saves, 0)
        let next = SteppedBackend(grant: Self.cancelGrant)
        let fresh = KoderaSignInService(configuration: try cancelConfiguration(), store: store, backend: next)
        let other = SignInAttempt()
        _ = await fresh.cancelSignIn(ticket)
        _ = try await Self.attempt(fresh, other).value
        XCTAssertEqual(next.opens, 1)
        XCTAssertEqual(store.saves, 1)
    }

    /// A cancelled attempt whose replaced copy could not be deleted still reports it: the caller must make
    /// the next launch wipe it, whatever the cancel.
    @MainActor
    func testACancelledAttemptStillReportsACopyItCouldNotDelete() async throws {
        let store = CountingStore(try storedCopy())
        store.failWipes(2)
        let backend = SteppedBackend(grant: Self.cancelGrant, holding: [.discovery])
        let service = KoderaSignInService(configuration: try cancelConfiguration(), store: store, backend: backend)
        let ticket = SignInAttempt()
        let running = Self.attempt(service, ticket)
        await fulfillment(of: [try XCTUnwrap(backend.reached[.discovery])], timeout: 5)
        let answer = await service.cancelSignIn(ticket)
        XCTAssertTrue(answer)
        backend.release(.discovery)
        let failed = await Self.failure(of: running)
        XCTAssertEqual(failed, .sessionNotWiped)
        XCTAssertEqual(store.saves, 0)
        XCTAssertEqual(backend.opens, 0)
    }

    /// The legacy entry points are unchanged: an untracked sign-in still runs, and an unknown cancel does
    /// not reach it.
    @MainActor
    func testTheUntrackedSignInIsUnchanged() async throws {
        let store = CountingStore()
        let backend = SteppedBackend(grant: Self.cancelGrant)
        let service = KoderaSignInService(configuration: try cancelConfiguration(), store: store, backend: backend)
        _ = await service.cancelSignIn(SignInAttempt())
        let session = try await service.signIn(issuer: Self.cancelIssuer)
        XCTAssertEqual(session.realm, "acme-sa")
        XCTAssertEqual(store.saves, 1)
    }
}

extension KoderaSignInServiceTests {
    func testColdRetirementRefusesAKeychainReadFailure() async throws {
        let backend = FakeBackend(authorize: .success(Self.grant))
        let service = KoderaSignInService(configuration: try configuration(), store: FailingStore(), backend: backend)
        do {
            _ = try await service.detachForSignOut(issuer: Self.issuer)
            XCTFail("a read failure must not look like there is no realm grant")
        } catch {
            XCTAssertTrue(error is TokenStoreFailure)
        }
        let calls = await backend.calls
        XCTAssertTrue(calls.isEmpty)
    }

    func testReplacementRevokesTheDetachedRefreshSuccessorBeforeAuthorizing() async throws {
        let entered = expectation(description: "detached refresh entered")
        let issuer = Self.issuer
        let backend = RetirementRotationBackend(issuer: issuer, entered: entered)
        let service = KoderaSignInService(configuration: try configuration(), store: InMemoryTokenStore(), backend: backend)
        _ = try await service.signIn(issuer: issuer)
        let detached = try await service.detachForSignOut(issuer: issuer)
        let owner = try XCTUnwrap(detached)
        let refreshing = Task { try await owner.idToken(subject: "alice") }
        await fulfillment(of: [entered], timeout: 2)
        let replacement = Task { try await service.signIn(issuer: issuer) }
        await backend.finishRefresh()
        _ = try await refreshing.value
        _ = try await replacement.value
        let events = await backend.events
        XCTAssertEqual(events, ["authorize", "refresh", "revoke-successor", "authorize"])
    }

    func testCancellingQueuedBackgroundRenewalDoesNotWaitForOrStartARefresh() async throws {
        let entered = expectation(description: "the first realm refresh is in flight")
        let backend = RetirementRotationBackend(issuer: Self.issuer, entered: entered)
        let service = KoderaSignInService(configuration: try configuration(), store: InMemoryTokenStore(), backend: backend)
        _ = try await service.signIn(issuer: Self.issuer)
        let first = Task { try await service.exchangeIDToken() }
        await fulfillment(of: [entered], timeout: 2)

        let cancelled = expectation(description: "queued renewal returns while the first refresh is held")
        let renewal = Task {
            defer { cancelled.fulfill() }
            do { _ = try await service.exchangeIDToken(); return true }
            catch { return false }
        }
        let deadline = ContinuousClock.now + .seconds(2)
        while await service.queuedForRefresh == 0, ContinuousClock.now < deadline {
            await Task.yield()
        }
        let queued = await service.queuedForRefresh
        XCTAssertEqual(queued, 1)
        renewal.cancel()
        await fulfillment(of: [cancelled], timeout: 2)
        let remaining = await service.queuedForRefresh
        XCTAssertEqual(remaining, 0)
        await backend.finishRefresh()
        _ = try await first.value
        let renewed = await renewal.value
        let events = await backend.events
        XCTAssertFalse(renewed)
        XCTAssertEqual(events, ["authorize", "refresh"])
    }
}

private actor RetirementRotationBackend: AuthorizationBackend {
    let issuer: String
    let entered: XCTestExpectation
    private var gate: CheckedContinuation<Void, Never>?
    private(set) var events: [String] = []

    init(issuer: String, entered: XCTestExpectation) {
        self.issuer = issuer
        self.entered = entered
    }

    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure) -> StoredGrant {
        events.append("authorize")
        return StoredGrant(issuer: self.issuer, archive: Data("original".utf8), subject: "alice")
    }

    func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
        let first = !events.contains("refresh")
        events.append("refresh")
        if first {
            await withCheckedContinuation {
                gate = $0
                entered.fulfill()
            }
        }
        let successor = StoredGrant(issuer: issuer, archive: Data("successor".utf8), subject: "alice")
        return FreshToken(accessToken: "fixture-access", grant: successor, idToken: "fixture-id")
    }

    func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {
        events.append("revoke-" + String(decoding: grant.archive, as: UTF8.self))
    }

    func finishRefresh() {
        gate?.resume()
        gate = nil
    }
}
