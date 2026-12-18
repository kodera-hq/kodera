import Foundation
import Security
import XCTest
import KoderaClient
import KoderaDomain
@testable import KoderaAuth

private final class FaultyTokenStore: TokenStore, @unchecked Sendable {
    private let lock = NSLock()
    private var data: Data?
    var failLoad: OSStatus?
    var failSave: OSStatus?
    var failWipe: OSStatus?
    private(set) var saveCount = 0
    private(set) var wipeCount = 0

    init(_ data: Data? = nil) { self.data = data }

    func load() throws(TokenStoreFailure) -> Data? {
        lock.lock()
        defer { lock.unlock() }
        if let failLoad { throw TokenStoreFailure.keychain(failLoad) }
        return data
    }

    func save(_ data: Data) throws(TokenStoreFailure) {
        lock.lock()
        defer { lock.unlock() }
        saveCount += 1
        if let failSave { throw TokenStoreFailure.keychain(failSave) }
        self.data = data
    }

    func wipe() throws(TokenStoreFailure) {
        lock.lock()
        defer { lock.unlock() }
        wipeCount += 1
        if let failWipe { throw TokenStoreFailure.keychain(failWipe) }
        self.data = nil
    }

    func peek() -> Data? { lock.withLock { data } }
}

private final class ScriptedKeychainHarness: @unchecked Sendable {
    private let lock = NSLock()
    private var stores: [String: FaultyTokenStore] = [:]
    var failWipeAll: OSStatus?

    func store(for account: String) -> FaultyTokenStore {
        lock.withLock {
            if let existing = stores[account] { return existing }
            let created = FaultyTokenStore()
            stores[account] = created
            return created
        }
    }

    func makeMultiStore(
        legacy: (any TokenStore)? = nil,
        loopback: LoopbackPolicy = .refuse
    ) -> KeychainMultiIssuerTokenStore {
        KeychainMultiIssuerTokenStore(
            item: { [weak self] account in
                if let store = self?.store(for: account) { return store }
                return InMemoryTokenStore()
            },
            listAccounts: { [weak self] () throws(TokenStoreFailure) -> [String] in
                guard let self else { return [] }
                return self.lock.withLock {
                    self.stores.compactMap { key, store in
                        store.peek() != nil ? key : nil
                    }
                }
            },
            wipeAllItems: { [weak self] () throws(TokenStoreFailure) -> Void in
                guard let self else { return }
                let fail = self.lock.withLock { self.failWipeAll }
                if let fail { throw TokenStoreFailure.keychain(fail) }
                self.lock.withLock {
                    for store in self.stores.values { try? store.wipe() }
                }
            },
            legacyStore: legacy,
            loopback: loopback
        )
    }
}

private actor MultiIssuerFakeBackend: AuthorizationBackend {
    var authorizeHandler: (@Sendable (AdmittedIssuer) async throws(BackendFailure) -> StoredGrant)?
    var refreshHandler: (@Sendable (StoredGrant, Bool) async throws(BackendFailure) -> FreshToken)?
    private(set) var revoked: [StoredGrant] = []
    private(set) var authorizedIssuers: [String] = []

    func setAuthorize(_ handler: @escaping @Sendable (AdmittedIssuer) async throws(BackendFailure) -> StoredGrant) {
        authorizeHandler = handler
    }

    func setRefresh(_ handler: @escaping @Sendable (StoredGrant, Bool) async throws(BackendFailure) -> FreshToken) {
        refreshHandler = handler
    }

    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure) -> StoredGrant {
        authorizedIssuers.append(issuer.issuer)
        guard let handler = authorizeHandler else {
            return StoredGrant(issuer: issuer.issuer, archive: Data("grant:\(issuer.realm)".utf8), subject: "sub-\(issuer.realm)")
        }
        return try await handler(issuer)
    }

    func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
        guard let handler = refreshHandler else {
            return FreshToken(accessToken: "tok-\(grant.issuer)", grant: grant, idToken: "id-\(grant.issuer)")
        }
        return try await handler(grant, forceRefresh)
    }

    func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {
        revoked.append(grant)
    }
}

final class MultiIssuerTokenStoreTests: XCTestCase {
    private static let communityIssuer = "https://auth.kodera.test/realms/community"
    private static let acmeIssuer = "https://auth.kodera.test/realms/acme-sa"
    private static let betaIssuer = "https://auth.kodera.test/realms/beta-org"

    private func configuration(loopback: LoopbackPolicy = .refuse) throws -> SignInConfiguration {
        try SignInConfiguration(
            clientID: "kodera-ios",
            admittedIssuerOrigins: ["https://auth.kodera.test"],
            loopback: loopback
        )
    }

    private func envelopeData(issuer: String, state: String = "s1") throws -> Data {
        struct Env: Codable { let version: Int; let issuer: String; let state: Data }
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return try encoder.encode(Env(version: 1, issuer: issuer, state: Data(state.utf8)))
    }

    func testOidcIssuerKeyCanonicalizeMatchesVaultAccountNameAndStrictGrammar() throws {
        let canonical = try OidcIssuerKey.canonicalize("  HTTPS://AUTH.KODERA.TEST:443/realms/acme-sa/  ")
        XCTAssertEqual(canonical, Self.acmeIssuer)
        XCTAssertEqual(
            try OidcIssuerKey.accountName(canonical),
            KeychainSessionVault.accountName(Self.acmeIssuer)
        )

        // Strict grammar rejections
        for bad in [
            "",
            "http://auth.kodera.test/realms/acme-sa",
            "http://localhost:8080/realms/acme-sa",
            "https://user@auth.kodera.test/realms/acme-sa",
            "https://auth.kodera.test/realms/acme-sa?x=1",
            "https://auth.kodera.test/realms/acme-sa#frag",
            "https://auth.kodera.test:/realms/acme-sa",
            "https://auth.kodera.test:0443/realms/acme-sa",
            "https://auth.kodera.test/realms/../acme-sa",
            "https://auth.kodera.test/realms/acme%20sa",
            "https://auth.kodera.test/other/acme-sa",
        ] {
            XCTAssertThrowsError(try OidcIssuerKey.canonicalize(bad, loopback: .refuse), "Expected rejection for \(bad)")
        }

        // Loopback admitted only under .admitForDevelopment, retaining explicit port
        let dev = try OidcIssuerKey.canonicalize("http://localhost:8080/realms/dev-team/", loopback: .admitForDevelopment)
        XCTAssertEqual(dev, "http://localhost:8080/realms/dev-team")
    }

    func testKeychainAttributesAreDeviceOnlyAndDataProtectionBound() {
        let item = KeychainTokenStore(service: KeychainMultiIssuerTokenStore.service, account: "issuer-test")
        XCTAssertEqual(item.service, "io.kodera.app.session.issuers")
        XCTAssertEqual(item.query[kSecAttrSynchronizable as String] as? Bool, false)
        XCTAssertEqual(item.query[kSecUseDataProtectionKeychain as String] as? Bool, true)
        let attrs = item.updateAttributes(Data("x".utf8))
        XCTAssertEqual(
            attrs[kSecAttrAccessible as String] as? String,
            kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String
        )
    }

    func testLegacyMigrationNeverWipesOnRecoverableWriteOrPointerFailure() throws {
        let legacy = FaultyTokenStore(try envelopeData(issuer: Self.communityIssuer))
        let harness = ScriptedKeychainHarness()
        let multi = harness.makeMultiStore(legacy: legacy)

        let issuerAccount = KeychainMultiIssuerTokenStore.issuerAccountPrefix
            + (try OidcIssuerKey.accountName(Self.communityIssuer))

        // 1. Fail per-issuer grant write -> legacy MUST survive intact
        harness.store(for: issuerAccount).failSave = errSecInteractionNotAllowed
        XCTAssertThrowsError(try multi.migrateLegacyIfNeeded())
        XCTAssertNotNil(legacy.peek(), "Legacy grant must NEVER be wiped when per-issuer write fails")
        XCTAssertEqual(legacy.wipeCount, 0)

        // 2. Allow grant write, fail directory pointer write -> legacy MUST STILL survive intact
        harness.store(for: issuerAccount).failSave = nil
        harness.store(for: KeychainMultiIssuerTokenStore.directoryAccount).failSave = errSecInteractionNotAllowed
        XCTAssertThrowsError(try multi.migrateLegacyIfNeeded())
        XCTAssertNotNil(legacy.peek(), "Legacy grant must NEVER be wiped when directory pointer write fails")
        XCTAssertEqual(legacy.wipeCount, 0)

        // 3. Succeed on retry -> replacement verified, active pointer set, legacy wiped cleanly (idempotent)
        harness.store(for: KeychainMultiIssuerTokenStore.directoryAccount).failSave = nil
        try multi.migrateLegacyIfNeeded()
        XCTAssertNil(legacy.peek())
        XCTAssertEqual(multi.activeIssuer(), Self.communityIssuer)
        XCTAssertEqual(try multi.load(issuer: Self.communityIssuer), try envelopeData(issuer: Self.communityIssuer))

        // Idempotent second call
        try multi.migrateLegacyIfNeeded()
        XCTAssertEqual(multi.activeIssuer(), Self.communityIssuer)
    }

    func testSaveAndActivateRollsBackAndReportsUnconfirmedRollback() throws {
        let harness = ScriptedKeychainHarness()
        let multi = harness.makeMultiStore()

        // Seed issuer A with an active organisation ID
        try multi.saveAndActivate(issuer: Self.communityIssuer, data: try envelopeData(issuer: Self.communityIssuer, state: "c1"))
        try multi.restoreActivePointer(activeIssuer: Self.communityIssuer, activeOrganisationId: "org-community")
        XCTAssertEqual(multi.loadKnownSpaces().activeOrganisationId, "org-community")

        // Fail directory save during saveAndActivate(issuer B) -> issuer B grant rolled back & issuer A preserved
        harness.store(for: KeychainMultiIssuerTokenStore.directoryAccount).failSave = errSecIO
        XCTAssertThrowsError(
            try multi.saveAndActivate(issuer: Self.acmeIssuer, data: try envelopeData(issuer: Self.acmeIssuer, state: "a1"))
        ) { error in
            XCTAssertFalse((error as? MultiIssuerStoreFailure)?.isRollbackUnconfirmed ?? true)
        }
        XCTAssertFalse(multi.hasStoredGrant(issuer: Self.acmeIssuer))
        XCTAssertEqual(multi.activeIssuer(), Self.communityIssuer)
        XCTAssertEqual(multi.loadKnownSpaces().activeOrganisationId, "org-community")

        // Fail BOTH directory save AND rollback wipe of issuer B -> throws .rollbackUnconfirmed
        let acmeAccount = KeychainMultiIssuerTokenStore.issuerAccountPrefix + (try OidcIssuerKey.accountName(Self.acmeIssuer))
        harness.store(for: acmeAccount).failWipe = errSecIO
        XCTAssertThrowsError(
            try multi.saveAndActivate(issuer: Self.acmeIssuer, data: try envelopeData(issuer: Self.acmeIssuer, state: "a1"))
        ) { error in
            XCTAssertTrue((error as? MultiIssuerStoreFailure)?.isRollbackUnconfirmed == true)
        }

        // Recover & switch to issuer B -> activeOrganisationId MUST be cleared when activeIssuer changes!
        harness.store(for: acmeAccount).failWipe = nil
        harness.store(for: KeychainMultiIssuerTokenStore.directoryAccount).failSave = nil
        try multi.saveAndActivate(issuer: Self.acmeIssuer, data: try envelopeData(issuer: Self.acmeIssuer, state: "a2"))
        XCTAssertEqual(multi.activeIssuer(), Self.acmeIssuer)
        XCTAssertNil(multi.loadKnownSpaces().activeOrganisationId)
    }

    func testKnownSpaceDirectoryRejectsUnauthorizedFieldsAndEnforcesQueueBarrier() async throws {
        // Inject a directory payload where one entry attempts to smuggle `"role"` / `"capabilities"`.
        let rawPayload: [String: Any] = [
            "version": 1,
            "activeIssuer": Self.communityIssuer,
            "spaces": [
                [
                    "organisationId": "org-bad",
                    "slug": "bad",
                    "name": "Bad Space",
                    "issuer": Self.communityIssuer,
                    "realm": "community",
                    "role": "admin",
                    "capabilities": ["invite"],
                ],
                [
                    "organisationId": "org-good",
                    "slug": "community",
                    "name": "Community",
                    "issuer": Self.communityIssuer,
                    "realm": "community",
                    "isDefaultCommunity": true,
                ],
            ],
            "knownIssuers": [Self.communityIssuer, Self.acmeIssuer],
            "signedOutSpaceKeys": [],
        ]
        let rawData = try JSONSerialization.data(withJSONObject: rawPayload)
        let decoded = try KnownSpaceDirectoryCodec.decode(rawData, loopback: .refuse)
        XCTAssertEqual(decoded.spaces.map(\.organisationId), ["org-good"])
        XCTAssertEqual(decoded.knownIssuers, [Self.communityIssuer, Self.acmeIssuer])

        // Persistence queue monotonic revision + sign-out deletion barrier
        let store = InMemoryMultiIssuerTokenStore()
        let queue = KnownSpaceDirectoryPersistenceQueue(store: store)
        let barrierBefore = queue.currentBarrierGeneration()
        let dir1 = KnownSpaceDirectory(activeIssuer: Self.communityIssuer, knownIssuers: [Self.communityIssuer])
        let dir2 = KnownSpaceDirectory(activeIssuer: Self.acmeIssuer, knownIssuers: [Self.communityIssuer, Self.acmeIssuer])

        let t1 = queue.enqueue(dir1, expectedBarrier: barrierBefore)
        let t2 = queue.enqueue(dir2, expectedBarrier: barrierBefore)
        _ = await t1.value
        let ok2 = await t2.value
        XCTAssertTrue(ok2)
        XCTAssertEqual(store.loadKnownSpaces().knownIssuers, [Self.communityIssuer, Self.acmeIssuer])
        XCTAssertNil(store.loadKnownSpaces().activeIssuer, "Metadata queue must never invent/overwrite store-owned activeIssuer")

        // Raise sign-out deletion barrier and confirm stale pre-barrier enqueue is rejected
        queue.raiseSignOutDeletionBarrier()
        await queue.drainBarrier()
        try store.wipeAll()
        let staleWrite = await queue.enqueue(dir1, expectedBarrier: barrierBefore).value
        XCTAssertFalse(staleWrite)
        XCTAssertNil(store.loadKnownSpaces().activeIssuer)
    }

    func testFirstLaunchWipesBothLegacyAndMultiIssuerStores() throws {
        let suiteName = "MultiIssuerFirstLaunch-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let legacy = InMemoryTokenStore(try envelopeData(issuer: Self.communityIssuer))
        let multi = InMemoryMultiIssuerTokenStore(legacyStore: legacy)
        try multi.saveAndActivate(issuer: Self.acmeIssuer, data: try envelopeData(issuer: Self.acmeIssuer))

        try FirstLaunch.wipeIfNewInstall(store: legacy, issuerStore: multi, defaults: defaults)
        XCTAssertNil(try legacy.load())
        XCTAssertFalse(multi.hasAnyStoredGrant())
        XCTAssertTrue(defaults.bool(forKey: FirstLaunch.markerKey))
    }

    func testConcurrentRefreshRotationPreservedAcrossIssuerSwitch() async throws {
        let store = InMemoryMultiIssuerTokenStore()
        let backend = MultiIssuerFakeBackend()
        let service = KoderaSignInService(configuration: try configuration(), issuerStore: store, backend: backend)

        // Sign in to issuer A (community) then issuer B (acme), then back to A
        _ = try await service.signIn(issuer: Self.communityIssuer)
        _ = try await service.signIn(issuer: Self.acmeIssuer)
        let backToA = await service.switchIssuer(to: Self.communityIssuer)
        guard case .switched = backToA else { return XCTFail("Expected switch to community") }

        // Script a slow refresh rotation on A that yields a rotated grant
        let refreshStarted = expectation(description: "refresh started")
        let allowRefreshFinish = AsyncStream<Void>.makeStream()
        let rotatedGrant = StoredGrant(
            issuer: Self.communityIssuer,
            archive: Data("rotated-community-grant".utf8),
            subject: "sub-community"
        )
        await backend.setRefresh { _, _ in
            refreshStarted.fulfill()
            for await _ in allowRefreshFinish.stream { break }
            return FreshToken(accessToken: "fresh-a", grant: rotatedGrant, idToken: "id-a")
        }

        let targetIssuer = Self.acmeIssuer
        let refreshTask = Task.detached { [service] in try await service.accessToken(forceRefresh: true) }
        await fulfillment(of: [refreshStarted], timeout: 2)

        // Start switching to issuer B while refresh on issuer A is in flight
        let switchTask = Task.detached { [service, targetIssuer] in
            await service.switchIssuer(to: targetIssuer, shouldCommit: { true })
        }
        try await Task.sleep(for: .milliseconds(30))
        allowRefreshFinish.continuation.yield(())
        allowRefreshFinish.continuation.finish()

        let token = try await refreshTask.value
        XCTAssertEqual(token.value, "fresh-a")
        let switched = await switchTask.value
        guard case let .switched(sessionB, _) = switched else { return XCTFail("Expected switch to acme") }
        XCTAssertEqual(sessionB.issuer, Self.acmeIssuer)

        // Verify issuer A's rotated grant was persisted before switching to issuer B!
        let persistedA = try XCTUnwrap(try store.load(issuer: Self.communityIssuer))
        XCTAssertTrue(String(decoding: persistedA, as: UTF8.self).contains(Data("rotated-community-grant".utf8).base64EncodedString()))
    }

    func testGlobalRetirementBarrierFencesRacingSignInAfterAuthorize() async throws {
        let store = InMemoryMultiIssuerTokenStore()
        let backend = MultiIssuerFakeBackend()
        let service = KoderaSignInService(configuration: try configuration(), issuerStore: store, backend: backend)

        let authStarted = expectation(description: "authorize started")
        let releaseAuth = AsyncStream<Void>.makeStream()
        await backend.setAuthorize { admitted in
            authStarted.fulfill()
            for await _ in releaseAuth.stream { break }
            return StoredGrant(issuer: admitted.issuer, archive: Data("raced".utf8), subject: "sub")
        }

        let targetIssuer = Self.acmeIssuer
        let signInTask = Task.detached { [service, targetIssuer] in
            try await service.signIn(issuer: targetIssuer, prompt: nil)
        }
        await fulfillment(of: [authStarted], timeout: 2)

        // Global sign-out fires concurrently while authorize() is in flight
        service.beginGlobalSignOut(retiringOwner: nil)
        releaseAuth.continuation.yield(())
        releaseAuth.continuation.finish()

        do {
            _ = try await signInTask.value
            XCTFail("Expected racing sign-in to fail closed with .cancelled")
        } catch let error as SignInFailure {
            XCTAssertEqual(error, .cancelled)
        }
        XCTAssertFalse(store.hasStoredGrant(issuer: Self.acmeIssuer))
    }

    func testSwitchIssuerAbortsWithZeroMutationsOnTransientDirectoryOutageAndRestoresPointerOnReject() async throws {
        let harness = ScriptedKeychainHarness()
        let multi = harness.makeMultiStore()
        let backend = MultiIssuerFakeBackend()
        let service = KoderaSignInService(configuration: try configuration(), issuerStore: multi, backend: backend)

        _ = try await service.signIn(issuer: Self.communityIssuer)
        _ = try await service.signIn(issuer: Self.acmeIssuer)
        try multi.restoreActivePointer(activeIssuer: Self.acmeIssuer, activeOrganisationId: "org-acme")

        // 1. Transient directory outage -> abort with .transientStorageFailure and ZERO mutations
        harness.store(for: KeychainMultiIssuerTokenStore.directoryAccount).failLoad = errSecInteractionNotAllowed
        let transient = await service.switchIssuer(to: Self.communityIssuer)
        XCTAssertEqual(transient, .transientStorageFailure)
        harness.store(for: KeychainMultiIssuerTokenStore.directoryAccount).failLoad = nil
        XCTAssertEqual(multi.activeIssuer(), Self.acmeIssuer)
        XCTAssertEqual(multi.loadKnownSpaces().activeOrganisationId, "org-acme")

        // 2. Rejected post-write commit restores BOTH activeIssuer AND activeOrganisationId!
        final class CounterBox: @unchecked Sendable {
            private let lock = NSLock()
            private var value = 0
            func next() -> Int {
                lock.withLock {
                    value += 1
                    return value
                }
            }
        }
        let counter = CounterBox()
        let rejected = await service.switchIssuer(to: Self.communityIssuer) {
            // Allow pre-checks (1..4), reject final post-setActiveIssuer check!
            counter.next() < 5
        }
        XCTAssertEqual(rejected, .superseded)
        XCTAssertEqual(multi.activeIssuer(), Self.acmeIssuer)
        XCTAssertEqual(multi.loadKnownSpaces().activeOrganisationId, "org-acme")
    }

    func testRetryPendingRetireIssuerNeverWipesFreshlyReauthenticatedSession() async throws {
        let harness = ScriptedKeychainHarness()
        let multi = harness.makeMultiStore()
        let backend = MultiIssuerFakeBackend()
        let service = KoderaSignInService(configuration: try configuration(), issuerStore: multi, backend: backend)

        _ = try await service.signIn(issuer: Self.communityIssuer)
        _ = try await service.signIn(issuer: Self.acmeIssuer)

        // Make wipe fail for acme -> acme enters pendingRetireIssuers
        let acmeAccount = KeychainMultiIssuerTokenStore.issuerAccountPrefix + (try OidcIssuerKey.accountName(Self.acmeIssuer))
        harness.store(for: acmeAccount).failWipe = errSecIO
        let firstWipe = await service.signOutIssuer(Self.acmeIssuer)
        XCTAssertFalse(firstWipe)
        let pendingBefore = await service.pendingRetireIssuersSnapshot()
        XCTAssertTrue(pendingBefore.contains(Self.acmeIssuer))
        let hasGrantWhilePending = await service.hasStoredGrant(issuer: Self.acmeIssuer)
        XCTAssertFalse(hasGrantWhilePending)

        // Recover wipe & retry pending retirement -> clears acme cleanly
        harness.store(for: acmeAccount).failWipe = nil
        let retried = await service.retryPendingRetireIssuer(Self.acmeIssuer)
        XCTAssertTrue(retried)
        XCTAssertFalse(multi.hasStoredGrant(issuer: Self.acmeIssuer))

        // Reauthenticate acme -> stale retryPendingRetireIssuer(acme) MUST NOT wipe the fresh grant!
        _ = try await service.signIn(issuer: Self.acmeIssuer)
        let staleRetry = await service.retryPendingRetireIssuer(Self.acmeIssuer)
        XCTAssertTrue(staleRetry)
        XCTAssertTrue(multi.hasStoredGrant(issuer: Self.acmeIssuer))
        let hasGrantAfterReauth = await service.hasStoredGrant(issuer: Self.acmeIssuer)
        XCTAssertTrue(hasGrantAfterReauth)
    }

    func testLegacyMigrationValidatesEnvelopeStateAndWipesCorruptLegacy() throws {
        // 1. Permanently corrupt legacy item (invalid base64 state) is wiped cleanly without looping
        let corruptLegacy = InMemoryTokenStore()
        try corruptLegacy.save(Data(#"{"version":1,"issuer":"https://auth.kodera.test/realms/community","state":"!!!not-base64!!!"}"#.utf8))
        let harness1 = ScriptedKeychainHarness()
        let multi1 = harness1.makeMultiStore(legacy: corruptLegacy)
        try multi1.migrateLegacyIfNeeded()
        XCTAssertNil(try corruptLegacy.load(), "Corrupt legacy item must be wiped instead of looping forever")
        XCTAssertFalse(multi1.hasAnyStoredGrant())

        // 2. Valid legacy envelope decodes typed `state: Data` before wiping legacy
        let validLegacy = InMemoryTokenStore()
        try validLegacy.save(try envelopeData(issuer: Self.communityIssuer, state: "migrated-ok"))
        let harness2 = ScriptedKeychainHarness()
        let multi2 = harness2.makeMultiStore(legacy: validLegacy)
        try multi2.migrateLegacyIfNeeded()
        XCTAssertNil(try validLegacy.load())
        let loaded = try XCTUnwrap(try multi2.load(issuer: Self.communityIssuer))
        let decoded = try OidcEnvelopeCodec.decode(loaded)
        XCTAssertEqual(decoded.state, Data("migrated-ok".utf8))
    }

    func testOidcIssuerKeyAlignsWithIssuerAdmissionOriginGrammar() {
        // Non-443 HTTPS port is rejected (matching IssuerAdmission.validateOrigin)
        XCTAssertThrowsError(try OidcIssuerKey.canonicalize("https://auth.kodera.test:8443/realms/community"))
        // Missing explicit port on HTTP loopback is rejected even in dev mode
        XCTAssertThrowsError(try OidcIssuerKey.canonicalize("http://localhost/realms/dev-team", loopback: .admitForDevelopment))
        // KnownSpace.spaceKey() defaults to .refuse matching canonicalIssuer()
        let devSpace = KnownSpace(
            organisationId: "org-dev",
            slug: "dev-team",
            name: "Dev Team",
            issuer: "http://localhost:8080/realms/dev-team",
            realm: "dev-team"
        )
        XCTAssertNil(devSpace.spaceKey())
        XCTAssertNotNil(devSpace.spaceKey(loopback: .admitForDevelopment))
    }

    func testDurablePendingRetireIssuersSurvivesRelaunchAndExcludesIssuer() async throws {
        let harness = ScriptedKeychainHarness()
        let multi = harness.makeMultiStore()
        let backend = MultiIssuerFakeBackend()
        let service1 = KoderaSignInService(configuration: try configuration(), issuerStore: multi, backend: backend)

        _ = try await service1.signIn(issuer: Self.communityIssuer)
        _ = try await service1.signIn(issuer: Self.acmeIssuer)

        let acmeAccount = KeychainMultiIssuerTokenStore.issuerAccountPrefix + (try OidcIssuerKey.accountName(Self.acmeIssuer))
        harness.store(for: acmeAccount).failWipe = errSecIO
        let firstWipe = await service1.signOutIssuer(Self.acmeIssuer)
        XCTAssertFalse(firstWipe)
        XCTAssertTrue(multi.loadKnownSpaces().pendingRetireIssuers.contains(Self.acmeIssuer))

        // Simulate cold relaunch with a brand-new KoderaSignInService over the same Keychain store
        let service2 = KoderaSignInService(configuration: try configuration(), issuerStore: multi, backend: backend)
        let storedBefore = await service2.storedIssuers()
        XCTAssertFalse(storedBefore.contains(Self.acmeIssuer))
        XCTAssertTrue(storedBefore.contains(Self.communityIssuer))
        let hasAcme = await service2.hasStoredGrant(issuer: Self.acmeIssuer)
        XCTAssertFalse(hasAcme)
        // While active issuer was cleared and acme wipe is still pending, restore() stays closed (never resurrects acme!)
        let restoredWhilePending = await service2.restore()
        XCTAssertNil(restoredWhilePending)

        // Storage recovers -> retryPendingRetireIssuer wipes acme cleanly on the relaunched service,
        // and subsequent restore() cleanly restores the healthy sibling community issuer.
        harness.store(for: acmeAccount).failWipe = nil
        let retried = await service2.retryPendingRetireIssuer(Self.acmeIssuer)
        XCTAssertTrue(retried)
        XCTAssertFalse(multi.hasStoredGrant(issuer: Self.acmeIssuer))
        XCTAssertFalse(multi.loadKnownSpaces().pendingRetireIssuers.contains(Self.acmeIssuer))
        let restoredAfterWipe = await service2.restore()
        XCTAssertEqual(restoredAfterWipe?.issuer, Self.communityIssuer)
    }

    func testOwnerBoundAccessTokenProviderBlocksStaleRequesterAfterIssuerSwitch() async throws {
        let store = InMemoryMultiIssuerTokenStore()
        let backend = MultiIssuerFakeBackend()
        let service = KoderaSignInService(configuration: try configuration(), issuerStore: store, backend: backend)

        _ = try await service.signIn(issuer: Self.communityIssuer)
        let ownerA = try XCTUnwrap(service.currentOwnerGenerationSnapshot())
        let boundA = OwnerBoundAccessTokenProvider(service: service, owner: ownerA)
        let tokA = try await boundA.accessToken(forceRefresh: false)
        XCTAssertEqual(tokA.session, ownerA)

        // Switch to issuer B -> stale ownerA requester MUST fail closed and NEVER end issuer B
        _ = try await service.signIn(issuer: Self.acmeIssuer)
        do throws(AccessTokenFailure) {
            _ = try await boundA.accessToken(forceRefresh: false)
            XCTFail("Stale owner-bound requester must never receive another issuer's token")
        } catch {
            XCTAssertEqual(error, .signedOut)
        }
        try await boundA.endSessionLocally(servedBy: ownerA)
        XCTAssertTrue(store.hasStoredGrant(issuer: Self.acmeIssuer))
        let liveB = try await service.accessToken(forceRefresh: false)
        XCTAssertNotEqual(liveB.session, ownerA)
    }

    func testSameIssuerSignInEmitsReplacedAndMetadataPreservesActiveIssuer() async throws {
        final class EndedCollector: @unchecked Sendable {
            private let lock = NSLock()
            var events: [SessionEnded] = []
            func append(_ e: SessionEnded) { lock.withLock { events.append(e) } }
        }
        let store = InMemoryMultiIssuerTokenStore()
        let backend = MultiIssuerFakeBackend()
        let service = KoderaSignInService(configuration: try configuration(), issuerStore: store, backend: backend)
        let collector = EndedCollector()
        await service.addSessionEndedListener { collector.append($0) }

        _ = try await service.signIn(issuer: Self.communityIssuer)
        _ = try await service.signIn(issuer: Self.communityIssuer)
        XCTAssertTrue(collector.events.contains(where: { $0.cause == .replaced }))

        // Single-writer check: updateKnownSpacesMetadata must NEVER overwrite store-owned activeIssuer
        _ = try await service.signIn(issuer: Self.acmeIssuer)
        try store.updateKnownSpacesMetadata(
            spaces: [],
            signedOutSpaceKeys: [],
            knownIssuers: [Self.communityIssuer],
            activeOrganisationId: "org-community",
            forIssuer: Self.communityIssuer
        )
        XCTAssertEqual(store.activeIssuer(), Self.acmeIssuer)
    }

    func testRollbackUnconfirmedWithBrokenDirectoryStillPersistsIndependentRetirementFenceAcrossRelaunch() async throws {
        // Codex P1-01: When `saveAndActivate` fails directory write AND rollback fails (`.rollbackUnconfirmed`),
        // the independent `pendingRetireAccount` Keychain slot MUST durably fence the orphaned issuer across
        // relaunches even while the directory item remains broken/unwritable!
        let harness = ScriptedKeychainHarness()
        let multi = harness.makeMultiStore()
        let backend = MultiIssuerFakeBackend()
        let service1 = KoderaSignInService(configuration: try configuration(), issuerStore: multi, backend: backend)

        _ = try await service1.signIn(issuer: Self.communityIssuer)

        let acmeAccount = KeychainMultiIssuerTokenStore.issuerAccountPrefix + (try OidcIssuerKey.accountName(Self.acmeIssuer))
        harness.store(for: KeychainMultiIssuerTokenStore.directoryAccount).failSave = errSecIO
        harness.store(for: acmeAccount).failWipe = errSecIO

        do throws(SignInFailure) {
            _ = try await service1.signIn(issuer: Self.acmeIssuer)
            XCTFail("Expected .storage on unconfirmed rollback")
        } catch {
            XCTAssertEqual(error, .storage)
        }
        // Directory still knows nothing about acme, yet independent pending-retire slot durably fences acme!
        XCTAssertTrue(multi.loadPendingRetireIssuers().contains(Self.acmeIssuer))
        XCTAssertTrue(multi.hasStoredGrant(issuer: Self.acmeIssuer))

        // Simulate cold relaunch with a brand-new KoderaSignInService while directory is still unwritable
        let service2 = KoderaSignInService(configuration: try configuration(), issuerStore: multi, backend: backend)
        let stored = await service2.storedIssuers()
        XCTAssertFalse(stored.contains(Self.acmeIssuer), "Orphaned issuer must remain excluded across relaunch")
        let hasAcme = await service2.hasStoredGrant(issuer: Self.acmeIssuer)
        XCTAssertFalse(hasAcme)

        // Recover wipe & directory -> retryPendingRetireIssuer cleanly destroys the orphaned grant!
        harness.store(for: KeychainMultiIssuerTokenStore.directoryAccount).failSave = nil
        harness.store(for: acmeAccount).failWipe = nil
        let cleaned = await service2.retryPendingRetireIssuer(Self.acmeIssuer)
        XCTAssertTrue(cleaned)
        XCTAssertFalse(multi.hasStoredGrant(issuer: Self.acmeIssuer))
        XCTAssertFalse(multi.loadPendingRetireIssuers().contains(Self.acmeIssuer))
        XCTAssertTrue(multi.hasStoredGrant(issuer: Self.communityIssuer))

        // Opus P2 #5: OwnerBoundAccessTokenProvider.signOut() in multi-issuer mode only retires its own issuer!
        _ = try await service2.signIn(issuer: Self.acmeIssuer)
        let acmeOwner = try XCTUnwrap(service2.currentOwnerGenerationSnapshot())
        let boundAcme = OwnerBoundAccessTokenProvider(service: service2, owner: acmeOwner, issuer: Self.acmeIssuer)
        try await boundAcme.signOut()
        XCTAssertFalse(multi.hasStoredGrant(issuer: Self.acmeIssuer))
        XCTAssertTrue(multi.hasStoredGrant(issuer: Self.communityIssuer), "Scoped signOut must never wipe sibling issuer")
    }
}
