import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest
@testable import KoderaClient

/// IO2's KoderaClient half: Core's advertised URL, its check, the `200` body check and the transport's
/// exchange seam. Synthetic values only.
final class MatrixSessionExchangeClientSideTests: XCTestCase {
    private static let server = "atelier.kodera.test"
    private static let orgId = "00000000-0000-4000-8000-000000000001"
    private static let channelId = "00000000-0000-4000-8000-000000000010"
    private static let subject = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    private static let deviceId = "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private static let vaultDeviceId = "01935800-0000-7000-8000-000000000042"
    private static let jsonHeaders = ["Content-Type": "application/json", "Cache-Control": "no-store"]
    private static var userId: String { "@\(subject):\(server)" }

    // MARK: The advertised URL

    func testAcceptsTheExchangePathOnTheServerNameOrAHostUnderIt() throws {
        let direct = try XCTUnwrap(MatrixSessionExchangeEndpoint.validate(
            "https://atelier.kodera.test/_kodera/matrix/session", serverName: Self.server))
        XCTAssertEqual(direct.url.absoluteString, "https://atelier.kodera.test/_kodera/matrix/session")
        XCTAssertEqual(direct.origin, "https://atelier.kodera.test")
        XCTAssertEqual(direct.signOutURL.absoluteString, "https://atelier.kodera.test/_kodera/matrix/session/sign-out")
        let under = try XCTUnwrap(MatrixSessionExchangeEndpoint.validate(
            "https://matrix.atelier.kodera.test/_kodera/matrix/session", serverName: Self.server))
        XCTAssertEqual(under.origin, "https://matrix.atelier.kodera.test")
    }

    func testRefusesEveryURLOutsideTheRule() {
        let refused: [String?] = [
            nil, "",
            "http://atelier.kodera.test/_kodera/matrix/session",
            "HTTPS://atelier.kodera.test/_kodera/matrix/session",
            "https://atelier.kodera.test:443/_kodera/matrix/session",
            "https://atelier.kodera.test:8448/_kodera/matrix/session",
            "https://user@atelier.kodera.test/_kodera/matrix/session",
            "https://user:pw@atelier.kodera.test/_kodera/matrix/session",
            "https://atelier.kodera.test/_kodera/matrix/session?next=x",
            "https://atelier.kodera.test/_kodera/matrix/session?",
            "https://atelier.kodera.test/_kodera/matrix/session#frag",
            "https://atelier.kodera.test/_kodera/matrix/session/",
            "https://atelier.kodera.test/_kodera/matrix/sessions",
            "https://atelier.kodera.test/_kodera/matrix/session/sign-out",
            "https://atelier.kodera.test/_kodera/matrix/%73ession",
            "https://atelier.kodera.test/",
            "https://evil.test/_kodera/matrix/session",
            "https://xatelier.kodera.test/_kodera/matrix/session",
            "https://kodera.test/_kodera/matrix/session",
            "https://atelier.kodera.test.evil.test/_kodera/matrix/session",
            "https://atelier.kodera.test\\@evil.test/_kodera/matrix/session",
            "https://atelier.kodera.test /_kodera/matrix/session",
            "https:///_kodera/matrix/session",
        ]
        for raw in refused {
            XCTAssertNil(MatrixSessionExchangeEndpoint.validate(raw, serverName: Self.server), raw ?? "nil")
        }
    }

    // MARK: The 200 body

    private func endpoint() throws -> MatrixSessionExchangeEndpoint {
        try XCTUnwrap(MatrixSessionExchangeEndpoint.validate("https://atelier.kodera.test/_kodera/matrix/session",
                                                            serverName: Self.server))
    }

    private func body(_ fields: [String: Any]) throws -> Data {
        try JSONSerialization.data(withJSONObject: fields)
    }

    private var good: [String: Any] {
        ["user_id": Self.userId, "device_id": Self.deviceId, "access_token": "mat_1",
         "refresh_token": "mar_1", "expires_in_ms": 300_000]
    }

    func testAWellFormedSessionForTheMemberIsAccepted() throws {
        guard case let .session(session) = try endpoint().decodeSession(body(good), expectedUserId: Self.userId) else {
            return XCTFail("expected a session")
        }
        XCTAssertEqual(session.userId, Self.userId)
        XCTAssertEqual(session.serverName, Self.server)
        XCTAssertEqual(session.homeserverOrigin, "https://atelier.kodera.test")
        XCTAssertEqual(session.deviceId, Self.deviceId)
        XCTAssertEqual(session.refreshToken, "mar_1")
    }

    func testAnotherMembersOrAnotherHomeserversSessionIsRefused() throws {
        for user in ["@00000000-0000-4000-8000-0000000000ff:\(Self.server)", "@\(Self.subject):evil.test",
                     "@\(Self.subject):\(Self.server).evil.test"] {
            var fields = good
            fields["user_id"] = user
            XCTAssertEqual(try endpoint().decodeSession(body(fields), expectedUserId: Self.userId),
                           .wrongUser(accessToken: "mat_1"), user)
        }
        // The expected user ID itself must be on the server name.
        var fields = good
        fields["user_id"] = "@\(Self.subject):evil.test"
        XCTAssertEqual(try endpoint().decodeSession(body(fields), expectedUserId: "@\(Self.subject):evil.test"),
                       .wrongUser(accessToken: "mat_1"))
    }

    func testMalformedBodiesAreRefusedAndTheirTokenIsReturnedForLogout() throws {
        var extra = good; extra["well_known"] = [:] as [String: Any]
        var badDevice = good; badDevice["device_id"] = "KDR1BCDEFGHIJKLMNOPQRSTUVWXYZ"
        var shortDevice = good; shortDevice["device_id"] = "KDRABC"
        var zero = good; zero["expires_in_ms"] = 0
        var noRefresh = good; noRefresh.removeValue(forKey: "refresh_token")
        var spaced = good; spaced["refresh_token"] = "a b"
        // The device comes back only when it is readable and valid: the logout is reserved for it.
        for fields in [extra, zero, noRefresh, spaced] {
            XCTAssertEqual(try endpoint().decodeSession(body(fields), expectedUserId: Self.userId),
                           .malformed(accessToken: "mat_1", deviceId: Self.deviceId))
        }
        for fields in [badDevice, shortDevice] {
            XCTAssertEqual(try endpoint().decodeSession(body(fields), expectedUserId: Self.userId),
                           .malformed(accessToken: "mat_1", deviceId: nil))
        }
        var noDevice = good; noDevice.removeValue(forKey: "device_id")
        XCTAssertEqual(try endpoint().decodeSession(body(noDevice), expectedUserId: Self.userId),
                       .malformed(accessToken: "mat_1", deviceId: nil))
        XCTAssertEqual(try endpoint().decodeSession(Data("[]".utf8), expectedUserId: Self.userId),
                       .malformed(accessToken: nil, deviceId: nil))
    }

    // MARK: Core's tenant read

    private func tenants(_ rows: [[String: Any]], next: String? = nil) throws -> Data {
        try JSONSerialization.data(withJSONObject: ["data": rows, "has_more": next != nil,
                                                    "next_cursor": next.map { $0 as Any } ?? NSNull()])
    }

    private func row(_ slug: String, status: String = "active", created: String,
                     url: Any = NSNull(), flag: Bool = true) -> [String: Any] {
        ["id": UUID().uuidString.lowercased(), "slug": slug, "status": status, "created_at": created,
         "matrix_session_exchange": flag, "matrix_session_exchange_url": url]
    }

    func testTheNewestTenantThatIsNotDeletedIsRead() throws {
        let newest = try XCTUnwrap(CoreTenantClient.newestTenant(tenants([
            row("old", created: "2026-01-01T00:00:00Z"),
            row("gone", status: "deleted", created: "2026-12-01T00:00:00Z", url: "https://gone.kodera.test/_kodera/matrix/session"),
            row("atelier", created: "2026-06-01T00:00:00.250Z", url: "https://atelier.kodera.test/_kodera/matrix/session"),
        ])))
        XCTAssertEqual(newest.slug, "atelier")
        XCTAssertEqual(newest.exchangeURL, "https://atelier.kodera.test/_kodera/matrix/session")
        XCTAssertNil(try CoreTenantClient.newestTenant(tenants([row("gone", status: "deleted", created: "2026-12-01T00:00:00Z")])))
        XCTAssertThrowsError(try CoreTenantClient.newestTenant(tenants([row("a", created: "2026-12-01T00:00:00Z", url: 3)])))
        XCTAssertThrowsError(try CoreTenantClient.newestTenant(Data("{}".utf8)))
        XCTAssertThrowsError(try CoreTenantClient.tenantPage(Data(#"{"data":[],"has_more":"yes"}"#.utf8)))
    }

    private func makeRequester() throws -> CoreRequester {
        try CoreRequester(coreApiOrigin: "https://core.test", loopback: .refuse, tokens: FakeTokens(),
                          protocolClass: URLProtocolFixture.self, timeout: 2)
    }

    private var tenantsPath: String { "/api/v1/organisations/\(Self.orgId)/tenants" }

    private func lookup(_ page: Data, status: Int = 200) async throws -> TenantExchangeLookup {
        URLProtocolFixture.install(.body(status: status, headers: Self.jsonHeaders, chunks: [page]))
        let result = await CoreTenantClient(requester: try makeRequester()).exchangeEndpoint(
            organisationId: Self.orgId, serverName: Self.server, matrixDomain: "kodera.test")
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, [tenantsPath])
        return result
    }

    func testOnlyTheAdvertisedURLIsUsedNeverTheDesiredStateFlag() async throws {
        let advertised = try await lookup(tenants([
            row("atelier", created: "2026-06-01T00:00:00Z", url: "https://atelier.kodera.test/_kodera/matrix/session"),
        ]))
        XCTAssertEqual(advertised, .advertised(try endpoint()))
        // The flag on with no URL: nothing is advertised.
        let flagOnly = try await lookup(tenants([row("atelier", created: "2026-06-01T00:00:00Z", flag: true)]))
        XCTAssertEqual(flagOnly, .notAdvertised)
        // A URL with the flag reading false still counts: clients act on the URL alone.
        let urlOnly = try await lookup(tenants([
            row("atelier", created: "2026-06-01T00:00:00Z", url: "https://atelier.kodera.test/_kodera/matrix/session", flag: false),
        ]))
        XCTAssertEqual(urlOnly, .advertised(try endpoint()))
    }

    func testAURLOutsideTheRuleOrAnotherHomeserverIsNotAdvertised() async throws {
        let outside = try await lookup(tenants([
            row("atelier", created: "2026-06-01T00:00:00Z", url: "https://evil.test/_kodera/matrix/session"),
        ]))
        XCTAssertEqual(outside, .notAdvertised)
        // The newest tenant names another homeserver than this session's.
        let other = try await lookup(tenants([
            row("atelier", created: "2026-06-01T00:00:00Z", url: "https://atelier.kodera.test/_kodera/matrix/session"),
            row("annexe", created: "2026-07-01T00:00:00Z", url: "https://annexe.kodera.test/_kodera/matrix/session"),
        ]))
        XCTAssertEqual(other, .notAdvertised)
        let failed = try await lookup(Data("{}".utf8), status: 500)
        XCTAssertEqual(failed, .unavailable)
    }

    func testTheTenantSlugNamesTheHomeserverEvenWhereTheOrganisationSlugDiffers() async throws {
        // Organisation `organisation`, active tenant `atelier`: the homeserver is the tenant's.
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [try tenants([
            row("atelier", created: "2026-06-01T00:00:00Z", url: "https://atelier.kodera.test/_kodera/matrix/session"),
        ])]))
        let client = CoreTenantClient(requester: try makeRequester())
        let resolved = await client.resolveTenant(organisationId: Self.orgId)
        XCTAssertEqual(resolved, .tenant(ResolvedTenant(slug: "atelier",
                                                        exchangeURL: "https://atelier.kodera.test/_kodera/matrix/session")))
        guard case let .tenant(tenant) = resolved else { return XCTFail("no tenant") }
        XCTAssertEqual(tenant.serverName(matrixDomain: "Kodera.Test"), "atelier.kodera.test")
        // Checked against the organisation's slug, the same URL is another homeserver's: nothing is sent there.
        let wrong = await client.exchangeEndpoint(organisationId: Self.orgId, serverName: "organisation.kodera.test",
                                                  matrixDomain: "kodera.test")
        XCTAssertEqual(wrong, .notAdvertised)
    }

    func testAnAllDeletedFirstPageIsFollowedToTheActiveTenantOnTheNextCursor() async throws {
        let deleted = (0..<50).map { row("gone\($0)", status: "deleted", created: "2026-12-01T00:00:00Z") }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [try tenants(deleted, next: "c2:page")]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [try tenants([
                row("atelier", created: "2026-06-01T00:00:00Z", url: "https://atelier.kodera.test/_kodera/matrix/session"),
            ])]),
        ])
        let found = await CoreTenantClient(requester: try makeRequester()).exchangeEndpoint(
            organisationId: Self.orgId, serverName: Self.server, matrixDomain: "kodera.test")
        XCTAssertEqual(found, .advertised(try endpoint()))
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, [tenantsPath, tenantsPath])
        XCTAssertNil(URLProtocolFixture.requests.first?.url?.query)
        XCTAssertEqual(URLProtocolFixture.requests.last?.url?.query, "cursor=c2%3Apage")
    }

    func testThePageBoundEndsTheReadWithoutSendingAnything() async throws {
        let deleted = [row("gone", status: "deleted", created: "2026-12-01T00:00:00Z")]
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [try tenants(deleted, next: "again")]))
        let resolved = await CoreTenantClient(requester: try makeRequester()).resolveTenant(organisationId: Self.orgId)
        XCTAssertEqual(resolved, .unavailable)
        XCTAssertEqual(URLProtocolFixture.requests.count, CoreTenantClient.maxTenantPages)
        // The last page says there is no more: no tenant at all.
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [try tenants(deleted)]))
        let none = await CoreTenantClient(requester: try makeRequester()).resolveTenant(organisationId: Self.orgId)
        XCTAssertEqual(none, .none)
        XCTAssertEqual(URLProtocolFixture.requests.count, 1)
    }

    // MARK: The transport's exchange seam

    private func session(user: String = userId, origin: String = "https://atelier.kodera.test",
                         access: String = "mat_x") throws -> PersistedMatrixSession {
        try PersistedMatrixSession(homeserverOrigin: origin, serverName: Self.server, userId: user,
                                   deviceId: Self.deviceId, accessToken: access, refreshToken: "mar_x")
    }

    private final class Calls: @unchecked Sendable {
        private let lock = NSLock()
        private var _requests: [MatrixExchangeRequest] = []
        private var _prompts = 0
        /// The vault's rows, one per slot (organisation binding), as the app's vault keeps them.
        private var _rows: [String: Data] = [:]
        private var _forgotten = 0
        private var _accessEnded = 0
        private var _workspaceReads = 0
        private var _removeFails = false
        var saveFails = false
        /// The app's shared record of ended accounts, as `AppSessionModel` wires it.
        let ended: MatrixAccessEndedAccounts
        private var _afterWrite: (@Sendable () -> Void)?
        private var _afterRead: (@Sendable () -> Void)?
        private var _afterSaved: (@Sendable () -> Void)?
        private var _afterEstablished: (@Sendable () -> Void)?
        private var _atSaveStart: (@Sendable () -> Void)?
        private var _atPrompt: (@Sendable () -> Void)?
        private var _runsOnSaved = true
        private var _endedRemovals = 0
        private var _refusedSaves = 0
        /// Stores the vault refused under its lock (an admission that no longer held, a device logout in flight).
        var refusedSaves: Int { lock.withLock { _refusedSaves } }
        func refusedSave() { lock.withLock { _refusedSaves += 1 } }
        init(store: (any MatrixAccessEndedStore)? = nil) { ended = MatrixAccessEndedAccounts(store: store) }
        /// Runs once, right after the next vault write (before `onSaved`).
        func atNextWrite(_ hook: @escaping @Sendable () -> Void) { lock.withLock { _afterWrite = hook } }
        func takeAfterWrite() -> (@Sendable () -> Void)? { lock.withLock { defer { _afterWrite = nil }; return _afterWrite } }
        /// Runs once, right after the next write's `onSaved` ran (still inside the vault's save).
        func atNextSaved(_ hook: @escaping @Sendable () -> Void) { lock.withLock { _afterSaved = hook } }
        func takeAfterSaved() -> (@Sendable () -> Void)? { lock.withLock { defer { _afterSaved = nil }; return _afterSaved } }
        /// Runs once, right after the next session was announced (the context is resolved; nothing sent yet).
        func atNextEstablished(_ hook: @escaping @Sendable () -> Void) { lock.withLock { _afterEstablished = hook } }
        func takeAfterEstablished() -> (@Sendable () -> Void)? {
            lock.withLock { defer { _afterEstablished = nil }; return _afterEstablished }
        }
        /// Runs once, as the next vault save starts (before its admission check under the lock).
        func atNextSaveStart(_ hook: @escaping @Sendable () -> Void) { lock.withLock { _atSaveStart = hook } }
        func takeAtSaveStart() -> (@Sendable () -> Void)? { lock.withLock { defer { _atSaveStart = nil }; return _atSaveStart } }
        /// Runs once, while the next sign-in sheet is open.
        func atNextPrompt(_ hook: @escaping @Sendable () -> Void) { lock.withLock { _atPrompt = hook } }
        func takeAtPrompt() -> (@Sendable () -> Void)? { lock.withLock { defer { _atPrompt = nil }; return _atPrompt } }
        /// Runs once, right after the next vault read returned its row.
        func atNextRead(_ hook: @escaping @Sendable () -> Void) { lock.withLock { _afterRead = hook } }
        func takeAfterRead() -> (@Sendable () -> Void)? { lock.withLock { defer { _afterRead = nil }; return _afterRead } }
        /// `false`: a vault that commits nothing under its lock (it never runs `onSaved`).
        var runsOnSaved: Bool {
            get { lock.withLock { _runsOnSaved } }
            set { lock.withLock { _runsOnSaved = newValue } }
        }
        var endedRemovals: Int { lock.withLock { _endedRemovals } }
        /// The app's removal of a row a store wrote under `admission` and then found unkept, as
        /// `AppSessionModel.removeStoredSessionOfUnkeptWrite` does it.
        func removeUnkept(_ admission: MatrixAccountAdmission?, accessToken: String,
                          slot: String = MatrixSessionExchangeClientSideTests.defaultSlot) -> Bool {
            let key = MatrixSessionExchangeClientSideTests.userId
            guard let generation = ended.claimUnkeptWriteRemoval(key, admission: admission, accessToken: accessToken,
                                                                 slot: slot, shouldRecord: { true })
            else { return false }
            takeAtUnkeptRemoval()?()
            enum Outcome { case removed, refused, failed }
            let keychainFails = removeFails
            let outcome: Outcome = vaultLock.withLock {
                // Under the vault lock, as `KeychainSessionVault.removeSession(_:isActive:)`: the check, then the
                // delete, which the Keychain may refuse (it throws).
                guard ended.canRemoveUnkeptWrite(key, generation: generation, accessToken: accessToken, slot: slot,
                                                 admissionGeneration: admission?.generation) else {
                    return .refused
                }
                if keychainFails { return .failed }
                lock.withLock { _rows[slot] = nil; _endedRemovals += 1 }
                return .removed
            }
            takeAfterUnkeptRemovalLock()?()
            switch outcome {
            case .removed:
                ended.unkeptWriteRemoved(key, accessToken: accessToken, slot: slot)
                return true
            case .refused, .failed:
                // Both of the app's branches: the removal refused under the lock, and the Keychain's failure.
                let recorded = ended.recordUnkeptRemovalFailed(key, generation: generation, accessToken: accessToken,
                                                               slot: slot, shouldRecord: { true })
                recordUnkeptFailure(recorded)
                return false
            }
        }
        private var _unkeptFailuresRecorded: [Bool] = []
        /// What each failed unkept cleanup's `recordUnkeptRemovalFailed` returned, in order.
        var unkeptFailuresRecorded: [Bool] { lock.withLock { _unkeptFailuresRecorded } }
        func recordUnkeptFailure(_ value: Bool) { lock.withLock { _unkeptFailuresRecorded.append(value) } }
        private var _afterUnkeptRemovalLock: (@Sendable () -> Void)?
        /// Runs once, once the next unkept row's removal released the vault lock (removed, refused or failed)
        /// and before anything is recorded for it.
        func afterNextUnkeptRemovalLock(_ hook: @escaping @Sendable () -> Void) {
            lock.withLock { _afterUnkeptRemovalLock = hook }
        }
        func takeAfterUnkeptRemovalLock() -> (@Sendable () -> Void)? {
            lock.withLock { defer { _afterUnkeptRemovalLock = nil }; return _afterUnkeptRemovalLock }
        }
        private var _atRecovery: (@Sendable () -> Void)?
        /// Runs once, as the next tapped recovery is asked for (`onAccountRecovered`), before it is.
        func atNextRecovery(_ hook: @escaping @Sendable () -> Void) { lock.withLock { _atRecovery = hook } }
        func takeAtRecovery() -> (@Sendable () -> Void)? { lock.withLock { defer { _atRecovery = nil }; return _atRecovery } }
        private var _atUnkeptRemoval: (@Sendable () -> Void)?
        /// Runs once, after the next unkept row's removal was claimed and before the vault lock is taken.
        func atNextUnkeptRemoval(_ hook: @escaping @Sendable () -> Void) { lock.withLock { _atUnkeptRemoval = hook } }
        func takeAtUnkeptRemoval() -> (@Sendable () -> Void)? {
            lock.withLock { defer { _atUnkeptRemoval = nil }; return _atUnkeptRemoval }
        }
        /// The app vault's lock: a seal (its checks, its write and `onSaved`) and a device logout's
        /// reservation never interleave.
        let vaultLock = NSRecursiveLock()
        private var _atUnkeptCleanup: (@Sendable () -> Void)?
        /// Runs once, as the next unkept row's cleanup starts (the writer found it unkept; nothing removed yet).
        func atNextUnkeptCleanup(_ hook: @escaping @Sendable () -> Void) { lock.withLock { _atUnkeptCleanup = hook } }
        func takeAtUnkeptCleanup() -> (@Sendable () -> Void)? {
            lock.withLock { defer { _atUnkeptCleanup = nil }; return _atUnkeptCleanup }
        }
        private var _presentsLikeTheApp = false
        private var _atPresent: (@Sendable () -> Void)?
        private var _starts = 0
        private var _cancelledSheets = 0
        /// The sheet is admitted and registered as the app's authorizer does (`MatrixSsoPresentation.begin`).
        var presentsLikeTheApp: Bool {
            get { lock.withLock { _presentsLikeTheApp } }
            set { lock.withLock { _presentsLikeTheApp = newValue } }
        }
        /// Runs once, between the sheet's admission and its start.
        func atNextPresent(_ hook: @escaping @Sendable () -> Void) { lock.withLock { _atPresent = hook } }
        func takeAtPresent() -> (@Sendable () -> Void)? { lock.withLock { defer { _atPresent = nil }; return _atPresent } }
        var starts: Int { lock.withLock { _starts } }
        func started() { lock.withLock { _starts += 1 } }
        var cancelledSheets: Int { lock.withLock { _cancelledSheets } }
        func sheetCancelled() { lock.withLock { _cancelledSheets += 1 } }
        /// The Keychain refuses the removal while this is set.
        var removeFails: Bool {
            get { lock.withLock { _removeFails } }
            set { lock.withLock { _removeFails = newValue } }
        }
        var workspaceReads: Int { lock.withLock { _workspaceReads } }
        func readWorkspace() -> Int { lock.withLock { _workspaceReads += 1; return _workspaceReads } }
        /// The vault removal of `slot`'s row: fails while `removeFails`, otherwise drops the stored session.
        func remove(slot: String = MatrixSessionExchangeClientSideTests.defaultSlot) -> Bool {
            lock.withLock {
                guard !_removeFails else { return false }
                _rows[slot] = nil; _forgotten += 1
                return true
            }
        }
        /// The vault removal of every row of the account, whichever slot stored it (the app's
        /// `KeychainSessionVault.removeAccountSession`): `false` while `removeFails` (nothing removed), `true`
        /// once every row is gone (also when there was none).
        func removeAllAccountRows() -> Bool {
            lock.withLock {
                guard !_removeFails else { return false }
                _rows.removeAll(); _forgotten += 1
                return true
            }
        }
        var reasons: [MatrixExchangeReason] { lock.withLock { _requests.map(\.reason) } }
        var requests: [MatrixExchangeRequest] { lock.withLock { _requests } }
        var prompts: Int { lock.withLock { _prompts } }
        /// The default slot's row (the single organisation most tests use).
        var saved: Data? { lock.withLock { _rows[MatrixSessionExchangeClientSideTests.defaultSlot] } }
        func saved(in slot: String) -> Data? { lock.withLock { _rows[slot] } }
        var forgotten: Int { lock.withLock { _forgotten } }
        var accessEnded: Int { lock.withLock { _accessEnded } }
        func request(_ r: MatrixExchangeRequest) { lock.withLock { _requests.append(r) } }
        func prompt() { lock.withLock { _prompts += 1 } }
        func save(_ d: Data, slot: String = MatrixSessionExchangeClientSideTests.defaultSlot) {
            lock.withLock { _rows[slot] = d }
        }
        /// A session already stored by an earlier run.
        func preload(_ d: Data, slot: String = MatrixSessionExchangeClientSideTests.defaultSlot) {
            lock.withLock { _rows[slot] = d }
        }
        func accessEndedHeard(_ generation: UInt64? = nil) {
            lock.withLock { _accessEnded += 1; _endedGenerations.append(generation) }
        }
        private var _endedGenerations: [UInt64?] = []
        /// The generations `onAccessEnded` was given, in order.
        var endedGenerations: [UInt64?] { lock.withLock { _endedGenerations } }
        private var _afterForget: (@Sendable () -> Void)?
        /// Runs once, right after the next `403`'s record and removal returned (before `onAccessEnded`).
        func atNextForget(_ hook: @escaping @Sendable () -> Void) { lock.withLock { _afterForget = hook } }
        func takeAfterForget() -> (@Sendable () -> Void)? { lock.withLock { defer { _afterForget = nil }; return _afterForget } }
        private var _admissionChecks: (@Sendable () -> Void)?
        /// Runs before every admission check from now on.
        func onAdmissionCheck(_ hook: @escaping @Sendable () -> Void) { lock.withLock { _admissionChecks = hook } }
        func admissionChecked() { lock.withLock { _admissionChecks }?() }
    }

    /// The vault slot of an organisation binding, as `AppSessionModel.vaultSlotKey` builds it.
    fileprivate static func slot(organisationId: String, vaultDeviceId: String = vaultDeviceId) -> String {
        "\(organisationId)\n\(vaultDeviceId)"
    }
    fileprivate static var defaultSlot: String { slot(organisationId: orgId) }

    private func transport(_ calls: Calls, fallback: Bool = true, organisationSlug: String = "atelier",
                           organisationId: String = orgId,
                           homeserverSlug: String? = nil,
                           workspace: (@Sendable (Int) -> WorkspaceOutcome?)? = nil, fence: SessionFence? = nil,
                           wired: Bool = true,
                           subject: (@Sendable () async throws(MatrixClientFailure) -> String)? = nil,
                           established: EstablishedCounter? = nil,
                           client roomClient: MatrixRoomClient? = nil,
                           exchanger: @escaping @Sendable (MatrixExchangeRequest) async throws(MatrixClientFailure) -> MatrixExchangeResult)
        throws -> MatrixChannelConversationTransport {
        let client = try roomClient
            ?? MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse, protocolClass: URLProtocolFixture.self)
        let snapshot = WorkspaceSnapshot(organisationId: Self.orgId, state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil), canInitialise: false,
            id: "00000000-0000-4000-8000-000000000020", categories: [],
            uncategorisedChannels: [WorkspaceChannel(id: Self.channelId, kind: .text, name: "general", templateKey: nil,
                topic: "", lifecycle: .active, roomState: .ready, isConfidential: false)])
        var resolver: (@Sendable () async throws(MatrixClientFailure) -> String)?
        if let homeserverSlug { resolver = { () async throws(MatrixClientFailure) -> String in homeserverSlug } }
        // Switched off (`wired: false`): no exchanger at all, today's path.
        var sessionExchanger: MatrixSessionExchanger?
        if wired {
            sessionExchanger = { request throws(MatrixClientFailure) in
                calls.request(request)
                return try await exchanger(request)
            }
        }
        return MatrixChannelConversationTransport(
            roomClient: client, organisationId: organisationId, organisationSlug: organisationSlug, matrixDomain: "kodera.test",
            vaultDeviceId: Self.vaultDeviceId, initialExpectedSubject: Self.subject,
            expectedSubjectProvider: { () async throws(MatrixClientFailure) -> String in
                guard let subject else { return Self.subject }
                return try await subject()
            },
            ssoAuthorizer: { req throws(MatrixClientFailure) -> MatrixSsoTokenGrant in
                if calls.presentsLikeTheApp {
                    // As `MatrixSsoAuthorizerBackend`: admitted and registered in one step, then started only
                    // while the lease holds; a lease cancelled later cancels the started sheet.
                    let lease = try MatrixSsoPresentation.begin()
                    defer { lease.end() }
                    lease.whenCancelled { calls.sheetCancelled() }
                    calls.takeAtPresent()?()
                    // The lease's check and the start as one step, as the backend does.
                    guard lease.performIfActive({ calls.started() }) != nil else { throw .accessEnded }
                    calls.takeAtPrompt()?()
                    if lease.isCancelled { throw .accessEnded }
                }
                calls.prompt()
                calls.takeAtPrompt()?()
                return try MatrixRoomClient.consumeSsoCallbackURI("\(req.callbackURI)&loginToken=sso_tok", expectedState: req.state)
            },
            loadVault: { org, vaultDevice in
                let row = calls.saved(in: Self.slot(organisationId: org, vaultDeviceId: vaultDevice))
                if row != nil { calls.takeAfterRead()?() }
                return row
            },
            saveVault: { org, vaultDevice, data, admissionHolds, onSaved throws(MatrixClientFailure) in
                let slot = Self.slot(organisationId: org, vaultDeviceId: vaultDevice)
                calls.takeAtSaveStart()?()
                if calls.saveFails { throw .protocolViolation }
                let device = (try? PersistedMatrixSession.decodeVaultData(data))?.deviceId ?? ""
                calls.vaultLock.lock()
                defer { calls.vaultLock.unlock() }
                // As the app's vault does: nothing onto a device whose logout is in flight.
                guard admissionHolds(), !calls.ended.hasActiveDeviceLogout(Self.userId, deviceId: device) else {
                    calls.refusedSave()
                    return false
                }
                calls.save(data, slot: slot)
                calls.takeAfterWrite()?()
                if calls.runsOnSaved {
                    // As the app's vault does under its lock: the transport's `recordStored` tries the recovery
                    // and records the device and token now stored, as one step.
                    onSaved()
                }
                calls.takeAfterSaved()?()
                return true
            },
            onSessionEstablished: { _ in
                established?.increment()
                calls.takeAfterEstablished()?()
            },
            fetchWorkspace: { _ in
                let read = calls.readWorkspace()
                return workspace?(read) ?? .loaded(snapshot)
            },
            sessionExchanger: sessionExchanger,
            interactiveFallbackAvailable: fallback,
            homeserverSlug: resolver,
            forgetVault: { _, _ in
                // As the app does: a `403` ends every session of the account, so every row goes.
                let ended = calls.ended.endRecordingGeneration(Self.userId) { _ in calls.removeAllAccountRows() }
                calls.takeAfterForget()?()
                return ended.generation
            },
            admitAccount: { tapped in
                // As the app does: a removal owed by a slot removes that slot's row, never this transport's own;
                // a whole account's removal removes every row of the account, never only this transport's.
                calls.ended.admission(Self.userId, memberTapped: tapped) { _, owed in
                    guard let owed else { return calls.removeAllAccountRows() }
                    return calls.remove(slot: owed)
                }
            },
            admissionCurrent: { admission in
                calls.admissionChecked()
                return calls.ended.isCurrent(Self.userId, admission)
            },
            onAccessEnded: { calls.accessEndedHeard($0) },
            onAccountRecovered: { admission, deviceId in
                calls.takeAtRecovery()?()
                return calls.ended.recovered(Self.userId, admission: admission, deviceId: deviceId)
            },
            forgetEndedVault: { org, vaultDevice, admission, accessToken in
                calls.takeAtUnkeptCleanup()?()
                return calls.removeUnkept(admission, accessToken: accessToken,
                                          slot: Self.slot(organisationId: org, vaultDeviceId: vaultDevice))
            },
            recoverySuperseded: {
                calls.ended.wasSupersededByRecovery(Self.userId, admission: $0, deviceId: $1, accessToken: $2)
            },
            beginDeviceLogout: { admission, deviceId, accessToken in
                calls.vaultLock.withLock {
                    calls.ended.beginDeviceLogout(Self.userId, deviceId: deviceId, admission: admission,
                                                  accessToken: accessToken)
                }
            },
            canStoreOnDevice: { calls.ended.canStoreOnDevice(Self.userId, deviceId: $1, admission: $0) },
            confirmStored: { calls.ended.confirmStoredSession(Self.userId, admission: $0, accessToken: $1) },
            restoredSessionUnkept: { calls.ended.isUnkeptStoredSession(Self.userId, accessToken: $0) },
            markUnkept: { calls.ended.markUnkeptStoredSession(Self.userId, accessToken: $0) },
            recordStored: { org, vaultDevice, deviceId, accessToken, recovering in
                if recovering != nil { calls.takeAtRecovery()?() }
                return calls.ended.recoverAndStoreSession(Self.userId,
                                                          slot: Self.slot(organisationId: org, vaultDeviceId: vaultDevice),
                                                          deviceId: deviceId, accessToken: accessToken,
                                                          recovering: recovering)
            },
            beginPresentation: { calls.ended.beginPresentation(Self.userId, admission: $0, lease: $1) },
            sessionFence: fence)
    }

    private var roomAnswers: [URLProtocolFixture.Response] {
        let dir = Data(#"{"room_id":"!room:atelier.kodera.test"}"#.utf8)
        return [.body(status: 200, headers: Self.jsonHeaders, chunks: [dir]),
                .body(status: 200, headers: Self.jsonHeaders, chunks: [dir]),
                .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s1","rooms":{"join":{"!room:atelier.kodera.test":{"state":{"events":[]},"timeline":{"events":[]}}}}}"#.utf8)])]
    }

    private var ssoAnswers: [URLProtocolFixture.Response] {
        [.body(status: 404, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
         .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"user_id":"\#(Self.userId)","access_token":"mtx_1","refresh_token":"mtr_1","device_id":"\#(Self.vaultDeviceId)"}"#.utf8)])]
    }

    func testAnExchangedSessionIsStoredAndUsedWithNoSignInSheet() async throws {
        let calls = Calls()
        let exchanged = try session()
        let transport = try transport(calls) { _ in .session(exchanged) }
        URLProtocolFixture.install(sequence: roomAnswers)
        let boot = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)
        XCTAssertEqual(boot.roomId, "!room:atelier.kodera.test")
        XCTAssertEqual(calls.requests, [MatrixExchangeRequest(reason: .noSession, serverName: Self.server,
                                                              expectedUserId: Self.userId)])
        XCTAssertEqual(calls.prompts, 0)
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), exchanged)
        XCTAssertEqual(transport.ownUserId, Self.userId)
        // No discovery and no Matrix login: the exchanged session carries its origin.
        XCTAssertFalse(URLProtocolFixture.requests.contains { ["/.well-known/matrix/client", "/_matrix/client/v3/login"].contains($0.url?.path) })
        XCTAssertTrue(URLProtocolFixture.requests.allSatisfy { $0.url?.host == "atelier.kodera.test" })
    }

    func testTheResolvedTenantSlugNamesTheHomeserverNotTheOrganisationSlug() async throws {
        let calls = Calls()
        let exchanged = try session()
        let transport = try transport(calls, organisationSlug: "organisation", homeserverSlug: "atelier") { _ in .session(exchanged) }
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)
        XCTAssertEqual(calls.requests.map(\.serverName), ["atelier.kodera.test"])
        XCTAssertEqual(calls.requests.map(\.expectedUserId), [Self.userId])
        let serverName = await transport.serverName
        XCTAssertEqual(serverName, "atelier.kodera.test")
        XCTAssertEqual(transport.ownUserId, Self.userId)
    }

    func testWithTheExchangeOnNotOfferedOrUnavailableFallsBackOnlyBehindATapWhereTheFallbackWorks() async throws {
        for result in [MatrixExchangeResult.notOffered, .unavailable] {
            // Polling where the fallback works: never the sheet, but "Open messages" at once.
            let polling = Calls()
            let first = try transport(polling) { _ in result }
            URLProtocolFixture.install(.body(status: 500, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
            do { _ = try await first.syncRoom(roomId: "!room:atelier.kodera.test", since: nil, allowsSignInPrompt: false); XCTFail() }
            catch { XCTAssertEqual(error, .interactionRequired) }
            XCTAssertEqual(polling.prompts, 0)
            XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
            // Polling where it does not: a lost connection.
            let pollingBlocked = Calls()
            let firstBlocked = try transport(pollingBlocked, fallback: false) { _ in result }
            do { _ = try await firstBlocked.syncRoom(roomId: "!room:atelier.kodera.test", since: nil, allowsSignInPrompt: false); XCTFail() }
            catch { XCTAssertEqual(error, .unauthorized) }
            XCTAssertEqual(pollingBlocked.prompts, 0)
            XCTAssertTrue(URLProtocolFixture.requests.isEmpty)

            // The member's tap on a platform without the fallback: "not available yet", no sheet.
            let blocked = Calls()
            let second = try transport(blocked, fallback: false) { _ in result }
            do { _ = try await second.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId,
                                                    allowsInteractiveFallback: true); XCTFail() }
            catch { XCTAssertEqual(error, .serviceUnavailable) }
            XCTAssertEqual(blocked.prompts, 0)

            // Where the fallback works, opening the channel or coming back to the app is no tap: "Open messages".
            let untapped = Calls()
            let third = try transport(untapped) { _ in result }
            URLProtocolFixture.install(sequence: ssoAnswers + roomAnswers)
            do { _ = try await third.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId); XCTFail() }
            catch { XCTAssertEqual(error, .interactionRequired) }
            do { _ = try await third.syncRoom(roomId: "!room:atelier.kodera.test", since: nil, allowsSignInPrompt: true); XCTFail() }
            catch { XCTAssertEqual(error, .interactionRequired) }
            XCTAssertEqual(untapped.prompts, 0)
            XCTAssertTrue(URLProtocolFixture.requests.isEmpty)

            // The tap: the sheet, once, for that one call.
            _ = try await third.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId,
                                              allowsInteractiveFallback: true)
            XCTAssertEqual(untapped.prompts, 1)
        }
    }

    func testTerminalAnswersNeverFallBack() async throws {
        for failure in [MatrixClientFailure.accessEnded, .rateLimited, .identityUnavailable] {
            let calls = Calls()
            let transport = try transport(calls) { _ throws(MatrixClientFailure) in throw failure }
            URLProtocolFixture.install(.body(status: 500, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
            do { _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId,
                                                       allowsInteractiveFallback: true); XCTFail() }
            catch { XCTAssertEqual(error, failure) }
            XCTAssertEqual(calls.prompts, 0)
            XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
        }
    }

    func testASessionForAnotherMemberIsLoggedOutAndRefused() async throws {
        let calls = Calls()
        let foreign = try session(user: "@00000000-0000-4000-8000-0000000000ff:\(Self.server)")
        let transport = try transport(calls) { _ in .session(foreign) }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        do { _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId); XCTFail() }
        catch { XCTAssertEqual(error, .forbidden) }
        XCTAssertNil(calls.saved)
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/logout"])
        XCTAssertEqual(URLProtocolFixture.requests.first?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_x")
    }

    func testAnIssuedSessionTheVaultCannotStoreIsLoggedOut() async throws {
        let calls = Calls()
        calls.saveFails = true
        let issued = try session(access: "mat_issued")
        let transport = try transport(calls) { _ in .session(issued) }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        do { _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId); XCTFail() }
        catch { XCTAssertEqual(error, .protocolViolation) }
        XCTAssertNil(calls.saved)
        // Nothing issued is left untracked: the session the vault could not keep is logged out.
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/logout"])
        XCTAssertEqual(URLProtocolFixture.requests.first?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_issued")
    }

    func testARefusedMatrixRefreshLeadsToASilentReExchange() async throws {
        let calls = Calls()
        let first = try session()
        let renewed = try PersistedMatrixSession(homeserverOrigin: first.homeserverOrigin, serverName: Self.server,
            userId: Self.userId, deviceId: Self.deviceId, accessToken: "mat_2", refreshToken: "mar_2")
        let transport = try transport(calls) { request in .session(request.reason == .noSession ? first : renewed) }
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)

        // A poll (no sheet allowed): the sync is refused, Synapse refuses the refresh, the re-exchange is silent.
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2","rooms":{"join":{}}}"#.utf8)]),
        ])
        _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false)
        XCTAssertEqual(calls.reasons, [.noSession, .refreshRefused])
        XCTAssertEqual(calls.prompts, 0)
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }.dropFirst(), ["/_matrix/client/v3/refresh", "/_matrix/client/v3/sync"])
        XCTAssertEqual(URLProtocolFixture.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_2")
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), renewed)
    }

    func testAccessEndedDropsThisHomeserversSessionSoNeitherAPollNorAReopenReusesIt() async throws {
        let calls = Calls()
        let first = try session(access: "mat_stale")
        let transport = try transport(calls) { request throws(MatrixClientFailure) in
            if request.reason == .noSession && calls.forgotten == 0 { return .session(first) }
            throw .accessEnded
        }
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)
        XCTAssertNotNil(calls.saved)

        // A poll: Matrix refuses the token and its refresh, the re-exchange answers 403.
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
        ])
        do { _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false); XCTFail() }
        catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertNil(calls.saved)
        XCTAssertEqual(calls.forgotten, 1)
        XCTAssertEqual(calls.accessEnded, 1)

        XCTAssertEqual(calls.ended.state(Self.userId), .ended)

        // The next poll: terminal for this homeserver. No Matrix request, no ID token, no second exchange.
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2","rooms":{"join":{}}}"#.utf8)]))
        do { _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false); XCTFail() }
        catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
        XCTAssertEqual(calls.reasons, [.noSession, .refreshRefused])

        // Reopening the channel: a new transport of the same session model is held off too.
        let reopened = try self.transport(calls) { _ throws(MatrixClientFailure) in throw .accessEnded }
        do { _ = try await reopened.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId); XCTFail() }
        catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.value(forHTTPHeaderField: "Authorization") == "Bearer mat_stale" })
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.url?.path.hasPrefix("/_matrix/") ?? false })
        XCTAssertEqual(calls.reasons, [.noSession, .refreshRefused])
        XCTAssertEqual(calls.prompts, 0)

        // Only the member's own tap tries this homeserver again: a fresh exchange, never the stale session.
        do { _ = try await reopened.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId,
                                                  allowsInteractiveFallback: true); XCTFail() }
        catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertEqual(calls.reasons, [.noSession, .refreshRefused, .noSession])
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.value(forHTTPHeaderField: "Authorization") == "Bearer mat_stale" })
    }

    func testAFailedRemovalAfterAccessEndedNeverLetsTheStaleSessionBeRestored() async throws {
        let calls = Calls()
        let first = try session(access: "mat_stale")
        let transport = try transport(calls) { request throws(MatrixClientFailure) in
            if request.reason == .noSession && calls.ended.state(Self.userId) == nil { return .session(first) }
            throw .accessEnded
        }
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)

        // The Keychain refuses the removal when the exchange answers 403.
        calls.removeFails = true
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
        ])
        do { _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false); XCTFail() }
        catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertNotNil(calls.saved, "the stale session is still stored")
        XCTAssertEqual(calls.ended.state(Self.userId), .removalPending)

        // Two polls, a reopened channel and even a tap: the removal is retried first and fails, so nothing
        // is restored and nothing is sent.
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2","rooms":{"join":{}}}"#.utf8)]))
        for _ in 0..<2 {
            do { _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false); XCTFail() }
            catch { XCTAssertEqual(error, .accessEnded) }
        }
        let reopened = try self.transport(calls) { _ in .session(first) }
        for tapped in [false, true] {
            do { _ = try await reopened.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId,
                                                      allowsInteractiveFallback: tapped); XCTFail() }
            catch { XCTAssertEqual(error, .accessEnded) }
        }
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.url?.path.hasPrefix("/_matrix/") ?? false })
        XCTAssertEqual(calls.reasons, [.noSession, .refreshRefused])

        // The Keychain recovers: the next automatic poll completes the removal and still sends nothing.
        calls.removeFails = false
        do { _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false); XCTFail() }
        catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertNil(calls.saved)
        XCTAssertEqual(calls.ended.state(Self.userId), .ended)
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
        XCTAssertEqual(calls.prompts, 0)
    }

    func testATapIsSpentByItsOwnCallEvenWhenCoreFailsBeforeTheExchange() async throws {
        let calls = Calls()
        // The tapped load's workspace read fails; later reads succeed.
        let transport = try transport(calls, workspace: { read in read == 1 ? .unavailable(.serviceUnavailable) : nil }) { _ in .unavailable }
        do { _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId,
                                                   allowsInteractiveFallback: true); XCTFail() }
        catch { XCTAssertEqual(error, .serviceUnavailable) }
        XCTAssertTrue(calls.requests.isEmpty)
        // The member backgrounds and comes back: the automatic load carries no permission of its own.
        URLProtocolFixture.install(sequence: ssoAnswers + roomAnswers)
        do { _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId); XCTFail() }
        catch { XCTAssertEqual(error, .interactionRequired) }
        do { _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: nil, allowsSignInPrompt: true); XCTFail() }
        catch { XCTAssertEqual(error, .interactionRequired) }
        XCTAssertEqual(calls.prompts, 0)
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
    }

    func testASessionIssuedAfterTheCallerWasCancelledIsNeverStoredAndIsLoggedOut() async throws {
        let calls = Calls()
        let issued = try session(access: "mat_issued")
        let transport = try transport(calls) { _ in
            // The channel closes as the exchange hands back its 200.
            withUnsafeCurrentTask { $0?.cancel() }
            return .session(issued)
        }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        let orgId = Self.orgId, channelId = Self.channelId
        let result = await Task { () -> MatrixClientFailure? in
            do throws(MatrixClientFailure) {
                _ = try await transport.bootstrapRoom(organisationId: orgId, channelId: channelId)
                return nil
            } catch { return error }
        }.value
        XCTAssertEqual(result, .signedOut)
        XCTAssertNil(calls.saved)
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/logout"])
        XCTAssertEqual(URLProtocolFixture.requests.first?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_issued")
        // The session fence ending in the same window is refused the same way.
        let fence = SessionFence()
        let fenced = try self.transport(calls, fence: fence) { _ in
            fence.invalidate()
            return .session(issued)
        }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        do { _ = try await fenced.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId); XCTFail() }
        catch { XCTAssertEqual(error, .signedOut) }
        XCTAssertNil(calls.saved)
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/logout"])
    }

    func testTheWorkspaceSyncsBeforeAnyRoomOpensAndNeverOpensTheSheet() async throws {
        let calls = Calls()
        let exchanged = try session()
        let transport = try transport(calls) { _ in .session(exchanged) }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"w1","rooms":{"join":{}}}"#.utf8)]))
        let batch = try await transport.syncWorkspace()
        XCTAssertEqual(batch, "w1")
        let request = try XCTUnwrap(URLProtocolFixture.requests.first)
        XCTAssertEqual(request.url?.path, "/_matrix/client/v3/sync")
        XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer mat_x")
        XCTAssertFalse(request.url?.query?.contains("rooms%22%3A%5B") ?? true)

        let none = Calls()
        let unavailable = try self.transport(none) { _ in .unavailable }
        do { _ = try await unavailable.syncWorkspace(); XCTFail() } catch { XCTAssertEqual(error, .interactionRequired) }
        let blocked = try self.transport(none, fallback: false) { _ in .unavailable }
        do { _ = try await blocked.syncWorkspace(); XCTFail() } catch { XCTAssertEqual(error, .unauthorized) }
        XCTAssertEqual(none.prompts, 0)
    }

    func testSwitchedOffARotatedSessionTheVaultCannotStoreIsNeverLoggedOut() async throws {
        let calls = Calls()
        calls.preload(try session(access: "mat_old").encodeVaultData())
        let transport = try transport(calls, wired: false) { _ in XCTFail("no exchange while switched off"); return .unavailable }
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)

        // A poll: the token is refused, Matrix rotates it, and the Keychain fails to save the rotation.
        calls.saveFails = true
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"access_token":"mat_rotated","refresh_token":"mar_rotated"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])
        do { _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false); XCTFail() }
        catch { XCTAssertEqual(error, .protocolViolation) }
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/sync", "/_matrix/client/v3/refresh"])
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.url?.path == "/_matrix/client/v3/logout" })
        XCTAssertTrue(calls.requests.isEmpty)
    }

    func testARestorationWaitingForTheSubjectNeverSendsASessionWhoseRemovalIsPending() async throws {
        let calls = Calls()
        let stale = try session(access: "mat_stale")
        calls.preload(try stale.encodeVaultData())
        let gate = SubjectGate()
        // The first transport passes admission, then waits for the member's subject.
        let waiting = try transport(calls, subject: { () async throws(MatrixClientFailure) -> String in
            await gate.wait(); return Self.subject
        }) { _ in .session(stale) }
        let held = Task { () -> MatrixClientFailure? in
            do throws(MatrixClientFailure) {
                _ = try await waiting.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false)
                return nil
            } catch { return error }
        }
        while !(await gate.entered) { await Task.yield() }

        // Meanwhile a second transport hears the `403` and the Keychain refuses the removal.
        let other = try transport(calls) { _ throws(MatrixClientFailure) in throw .accessEnded }
        calls.removeFails = true
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
        ])
        do { _ = try await other.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false); XCTFail() }
        catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertEqual(calls.ended.state(Self.userId), .removalPending)
        XCTAssertNotNil(calls.saved, "the stale session is still stored")

        // The first transport resumes: no sync, nothing carrying the stale bearer.
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2","rooms":{"join":{}}}"#.utf8)]))
        await gate.open()
        let failure = await held.value
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.value(forHTTPHeaderField: "Authorization") == "Bearer mat_stale" })
    }

    func testAFailedTappedRecoveryKeepsTheAccountEndedForEveryUntappedTry() async throws {
        let calls = Calls()
        let first = try session(access: "mat_stale")
        let renewed = try session(access: "mat_new")
        let answers = AnswerScript()
        let transport = try transport(calls) { _ throws(MatrixClientFailure) in try answers.next() }
        answers.push(.success(.session(first)))
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)

        // A `403`: the session is removed and the account ended.
        answers.push(.failure(.accessEnded))
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
        ])
        do { _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false); XCTFail() }
        catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertEqual(calls.ended.state(Self.userId), .ended)

        // The member taps Retry; fresh identity is not available just now.
        answers.push(.failure(.identityUnavailable))
        do { _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId,
                                                   allowsInteractiveFallback: true); XCTFail() }
        catch { XCTAssertEqual(error, .identityUnavailable) }
        XCTAssertEqual(calls.ended.state(Self.userId), .ended)
        XCTAssertEqual(calls.requests.count, 3)

        // Untapped: the workspace sync, a poll and a reopened channel never reach the exchanger.
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2","rooms":{"join":{}}}"#.utf8)]))
        do { _ = try await transport.syncWorkspace(); XCTFail() } catch { XCTAssertEqual(error, .accessEnded) }
        do { _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false); XCTFail() }
        catch { XCTAssertEqual(error, .accessEnded) }
        let reopened = try self.transport(calls) { _ throws(MatrixClientFailure) in try answers.next() }
        do { _ = try await reopened.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId); XCTFail() }
        catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertEqual(calls.requests.count, 3)
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)

        // A tap whose exchange succeeds and is stored ends the ended state; then untapped work goes on.
        answers.push(.success(.session(renewed)))
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await reopened.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId,
                                             allowsInteractiveFallback: true)
        XCTAssertNil(calls.ended.state(Self.userId))
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), renewed)
    }

    func testAPollOfALoadedChannelSaysOpenMessagesWhereTheFallbackWorks() async throws {
        let calls = Calls()
        let first = try session()
        let answers = AnswerScript()
        let transport = try transport(calls) { _ throws(MatrixClientFailure) in try answers.next() }
        answers.push(.success(.session(first)))
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)

        // The timer poll: the token and its refresh are refused and the exchange answers 404.
        answers.push(.success(.unavailable))
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
        ])
        do { _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false); XCTFail() }
        catch { XCTAssertEqual(error, .interactionRequired) }
        XCTAssertEqual(calls.prompts, 0)
        XCTAssertEqual(calls.reasons, [.noSession, .refreshRefused])
    }

    func testAnUntappedExchangeAnsweredAfterASiblingsAccessEndedIsLoggedOutAndNeverStored() async throws {
        let calls = Calls()
        let late = try session(access: "mat_late")
        let gate = SubjectGate()
        // The workspace start's exchange is admitted (nothing ended yet), then waits for its answer.
        let first = try transport(calls) { _ in await gate.wait(); return .session(late) }
        let held = Task { () -> MatrixClientFailure? in
            do throws(MatrixClientFailure) { _ = try await first.syncWorkspace(); return nil } catch { return error }
        }
        while !(await gate.entered) { await Task.yield() }

        // Meanwhile a sibling transport hears the `403`: its stored session is removed and the account ended.
        let sibling = try transport(calls) { _ throws(MatrixClientFailure) in throw .accessEnded }
        do { _ = try await sibling.syncWorkspace(); XCTFail() } catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertEqual(calls.ended.state(Self.userId), .ended)

        // The delayed `200`: logged out at once, never stored, the account stays ended, and nothing syncs.
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        await gate.open()
        let failure = await held.value
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertNil(calls.saved)
        XCTAssertEqual(calls.ended.state(Self.userId), .ended)
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/logout"])
        XCTAssertEqual(URLProtocolFixture.requests.first?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_late")
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.url?.path == "/_matrix/client/v3/sync" })
        // Refused before the write: only the sibling's removal and notice happened.
        XCTAssertEqual(calls.forgotten, 1)
        XCTAssertEqual(calls.accessEnded, 1)

        // Every later untapped try is still held back.
        do { _ = try await first.syncWorkspace(); XCTFail() } catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertEqual(calls.requests.count, 2)
    }

    func testATappedRetryWhoseSessionWasRemovedWhileItWaitedGoesStraightToAFreshExchange() async throws {
        let calls = Calls()
        let stale = try session(access: "mat_stale")
        let renewed = try session(access: "mat_new")
        let answers = AnswerScript()
        let gate = SubjectGate(holding: false)
        let transport = try transport(calls, subject: { () async throws(MatrixClientFailure) -> String in
            await gate.wait(); return Self.subject
        }) { _ throws(MatrixClientFailure) in try answers.next() }
        answers.push(.success(.session(stale)))
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)

        // The member taps Try again; the room lookup is refused (`401`) and the retry waits for the subject.
        answers.push(.success(.session(renewed)))
        await gate.hold()
        let refused = URLProtocolFixture.Response.body(status: 401, headers: Self.jsonHeaders,
                                                       chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)])
        URLProtocolFixture.install(sequence: [refused, refused, refused] + roomAnswers)
        let orgId = Self.orgId, channelId = Self.channelId
        let tapped = Task { () -> MatrixClientFailure? in
            do throws(MatrixClientFailure) {
                _ = try await transport.bootstrapRoom(organisationId: orgId, channelId: channelId,
                                                      allowsInteractiveFallback: true)
                return nil
            } catch { return error }
        }
        while !(await gate.entered) { await Task.yield() }

        // Meanwhile a sibling hears the `403` and the Keychain refuses the removal; then the Keychain recovers.
        let sibling = try self.transport(calls) { _ throws(MatrixClientFailure) in throw .accessEnded }
        calls.removeFails = true
        do { _ = try await sibling.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false); XCTFail() }
        catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertEqual(calls.ended.state(Self.userId), .removalPending)
        calls.removeFails = false
        let beforeResume = URLProtocolFixture.requests.count

        // The tapped retry removes the stale row, never spends its refresh token, and exchanges afresh.
        await gate.open()
        let failure = await tapped.value
        XCTAssertNil(failure)
        let resumed = URLProtocolFixture.requests.dropFirst(beforeResume)
        XCTAssertFalse(resumed.contains { $0.url?.path == "/_matrix/client/v3/refresh" })
        XCTAssertFalse(resumed.contains { $0.value(forHTTPHeaderField: "Authorization") == "Bearer mat_stale" })
        XCTAssertEqual(URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/refresh" }.count, 1,
                       "only the sibling's own refresh")
        XCTAssertEqual(calls.reasons, [.noSession, .refreshRefused, .noSession])
        XCTAssertEqual(calls.forgotten, 1)
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), renewed)
        XCTAssertNil(calls.ended.state(Self.userId))
        XCTAssertEqual(calls.prompts, 0)
    }

    func testATappedSyncNeverReusesASessionCachedBeforeASiblingsAccessEnded() async throws {
        let calls = Calls()
        let stale = try session(access: "mat_stale")
        let renewed = try session(access: "mat_new")
        let answers = AnswerScript()
        let warm = try transport(calls) { _ throws(MatrixClientFailure) in try answers.next() }
        answers.push(.success(.session(stale)))
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await warm.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)

        // A sibling hears the `403` and removes the stored session; the warm transport's cache is not cleared
        // yet (the app clears it later, on the main actor).
        let sibling = try transport(calls) { _ throws(MatrixClientFailure) in throw .accessEnded }
        let refused = URLProtocolFixture.Response.body(status: 401, headers: Self.jsonHeaders,
                                                       chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)])
        URLProtocolFixture.install(sequence: [refused, refused])
        do { _ = try await sibling.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false); XCTFail() }
        catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertEqual(calls.ended.state(Self.userId), .ended)
        XCTAssertNil(calls.saved)

        // The member taps: the removed session's bearer and refresh token are never used; a fresh exchange.
        answers.push(.success(.session(renewed)))
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders,
                                         chunks: [Data(#"{"next_batch":"s2","rooms":{"join":{}}}"#.utf8)]))
        _ = try await warm.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: true,
                                    allowsInteractiveFallback: true)
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/sync"])
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.value(forHTTPHeaderField: "Authorization") == "Bearer mat_stale" })
        XCTAssertEqual(URLProtocolFixture.requests.first?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_new")
        XCTAssertEqual(calls.reasons, [.noSession, .refreshRefused, .noSession])
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), renewed)
        XCTAssertNil(calls.ended.state(Self.userId))
        XCTAssertEqual(calls.prompts, 0)
    }

    func testASessionIssuedByATappedRecoveryRefreshesItsOwnTokenOnA401() async throws {
        let calls = Calls()
        calls.ended.record(Self.userId, removed: true)
        let issued = try session(access: "mat_issued")
        let transport = try transport(calls) { _ in .session(issued) }
        // The tapped sync exchanges (the account recovers), its first sync is refused, the refresh rotates.
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"access_token":"mat_rotated","refresh_token":"mar_rotated"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2","rooms":{"join":{}}}"#.utf8)]),
        ])
        _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: true,
                                         allowsInteractiveFallback: true)
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path },
                       ["/_matrix/client/v3/sync", "/_matrix/client/v3/refresh", "/_matrix/client/v3/sync"])
        XCTAssertEqual(URLProtocolFixture.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_rotated")
        XCTAssertEqual(calls.reasons, [.noSession], "the recovery's own generation is never taken for a sibling's `403`")
        XCTAssertNil(calls.ended.state(Self.userId))
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)).accessToken, "mat_rotated")

        // The next untapped poll reuses the rotated session.
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders,
                                         chunks: [Data(#"{"next_batch":"s3","rooms":{"join":{}}}"#.utf8)]))
        _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s2", allowsSignInPrompt: false)
        XCTAssertEqual(URLProtocolFixture.requests.first?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_rotated")
        XCTAssertEqual(calls.reasons, [.noSession])
    }

    // MARK: Round 3e

    func testAStaleStoreCompletionNeverDeletesASiblingsRecoveredSession() async throws {
        let calls = Calls()
        calls.ended.record(Self.userId, removed: true)
        let ended = calls.ended.generation(Self.userId)
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        // A vault that commits nothing under its lock: tapped try A writes its row, then tapped sibling B (admitted
        // at the same ended generation) writes its own row and recovers the account before A looks again.
        calls.runsOnSaved = false
        calls.atNextWrite {
            let admittedB = MatrixAccountAdmission(generation: ended, memberTapped: true, wasEnded: true)
            calls.save((try? siblings.encodeVaultData()) ?? Data())
            XCTAssertNotNil(calls.ended.recovered(Self.userId, admission: admittedB, deviceId: siblings.deviceId))
        }
        let transportA = try transport(calls) { _ in .session(mine) }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        do {
            _ = try await transportA.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: true,
                                              allowsInteractiveFallback: true)
            XCTFail("A's session is never used")
        } catch {
            XCTAssertEqual(error, .accessEnded)
        }
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), siblings,
                       "B's recovered row survives")
        XCTAssertNil(calls.ended.state(Self.userId), "the recovery is never undone")
        XCTAssertEqual(calls.forgotten, 0)
        XCTAssertEqual(calls.endedRemovals, 0)
        XCTAssertEqual(calls.accessEnded, 0)
        // B's session lives on the same device: A's is dropped without a logout, which would end B's too.
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty, "\(URLProtocolFixture.requests.map { $0.url?.path })")
    }

    func testAStaleStoreCompletionAfterASiblings403RemovesOnlyTheEndedRow() async throws {
        let calls = Calls()
        let mine = try session(access: "mat_a")
        // A vault that commits nothing under its lock: a sibling's `403` and its removal complete without
        // seeing A's write, so A's row is still there once A looks again.
        calls.runsOnSaved = false
        calls.atNextWrite { calls.ended.end(Self.userId) { _ in true } }
        let transportA = try transport(calls) { _ in .session(mine) }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        do {
            _ = try await transportA.syncWorkspace()
            XCTFail("A's session is never used")
        } catch {
            XCTAssertEqual(error, .accessEnded)
        }
        XCTAssertNil(calls.saved, "the row stored after the account ended is removed")
        XCTAssertEqual(calls.endedRemovals, 1)
        XCTAssertEqual(calls.ended.state(Self.userId), .ended, "removed at the ended state, never past it")
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/logout"])
    }

    func testASessionRestoredWhileASiblingsAccessEndedIsNeverAnnouncedOrSent() async throws {
        let calls = Calls()
        calls.preload(try session(access: "mat_stored").encodeVaultData())
        let established = EstablishedCounter()
        // The row is read; before the read returns, a sibling's `403` and its removal complete.
        calls.atNextRead { calls.ended.end(Self.userId) { _ in calls.remove() } }
        let transport = try transport(calls, established: established) { _ in XCTFail(); return .notOffered }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        do {
            _ = try await transport.syncWorkspace()
            XCTFail()
        } catch {
            XCTAssertEqual(error, .accessEnded)
        }
        XCTAssertEqual(established.value, 0)
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty, "no `/sync`, nothing at all is sent")
        XCTAssertTrue(calls.requests.isEmpty)
        // The account is ended: the next untapped try is held back too, and nothing was cached.
        do { _ = try await transport.syncWorkspace(); XCTFail() } catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
    }

    func testAnExchangeAnsweredWhileASiblingsMarkerWriteFailedStoresNothing() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        let late = try session(access: "mat_late")
        let gate = SubjectGate()
        let transport = try transport(calls) { _ in await gate.wait(); return .session(late) }
        let held = Task { () -> MatrixClientFailure? in
            do throws(MatrixClientFailure) { _ = try await transport.syncWorkspace(); return nil } catch { return error }
        }
        while !(await gate.entered) { await Task.yield() }

        // Another account's `403`: its removal fails, and so does its marker write.
        store.failsSaves = true
        let other = MatrixAccessEndedAccounts.accountKey(issuer: "https://auth.kodera.test/realms/b",
                                                         serverName: Self.server, userId: Self.userId)
        XCTAssertFalse(calls.ended.end(other) { _ in false })
        XCTAssertFalse(calls.ended.isPersisted)

        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        await gate.open()
        let failure = await held.value
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertNil(calls.saved, "nothing is stored while a `403` could be lost by a relaunch")
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/logout"])
        XCTAssertEqual(URLProtocolFixture.requests.first?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_late")
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.url?.path == "/_matrix/client/v3/sync" })
    }

    func testATapped401ArrivingAfterTheCacheWasForgottenStillExchangesAfresh() async throws {
        let calls = Calls()
        let stale = try session(access: "mat_stale")
        let renewed = try session(access: "mat_new")
        let answers = AnswerScript()
        let transport = try transport(calls) { _ throws(MatrixClientFailure) in try answers.next() }
        answers.push(.success(.session(stale)))
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)

        // The member's tapped sync is sent with the cached session; its `401` is held.
        let gate = URLProtocolResponseGate()
        let refused = Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)
        URLProtocolFixture.install(sequence: [
            .gated(status: 401, data: refused, gate: gate),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2","rooms":{"join":{}}}"#.utf8)]),
        ])
        let tapped = Task { () -> MatrixClientFailure? in
            do throws(MatrixClientFailure) {
                _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: true,
                                                 allowsInteractiveFallback: true)
                return nil
            } catch { return error }
        }
        await gate.waitUntilStarted()

        // Meanwhile a sibling's `403` removes the stored row, and the app drops this transport's cache.
        calls.ended.end(Self.userId) { _ in calls.remove() }
        await transport.forgetCachedSession()
        answers.push(.success(.session(renewed)))
        gate.release()

        let failure = await tapped.value
        XCTAssertNil(failure)
        XCTAssertEqual(calls.reasons, [.noSession, .noSession], "a fresh exchange, never a refresh")
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.url?.path == "/_matrix/client/v3/refresh" })
        XCTAssertEqual(URLProtocolFixture.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_new")
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), renewed)
        XCTAssertNil(calls.ended.state(Self.userId))
        XCTAssertEqual(calls.prompts, 0)
    }
}

// MARK: Round 3f

extension MatrixSessionExchangeClientSideTests {
    /// Another account's `403` whose removal and marker write both fail: the record is unconfirmed from now on.
    private static func failOtherAccountsMarkerWrite(_ calls: Calls, _ store: SwitchableEndedStore) {
        store.failsSaves = true
        let other = MatrixAccessEndedAccounts.accountKey(issuer: "https://auth.kodera.test/realms/b",
                                                         serverName: Self.server, userId: Self.userId)
        XCTAssertFalse(calls.ended.end(other) { _ in false })
        XCTAssertFalse(calls.ended.isPersisted)
    }

    private func tappedSync(_ transport: MatrixChannelConversationTransport) async -> MatrixClientFailure? {
        do throws(MatrixClientFailure) {
            _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: true,
                                             allowsInteractiveFallback: true)
            return nil
        } catch { return error }
    }

    func testAnEndedAccountNeverRecoversWhileAnotherAccountsMarkerWriteFailedBeforeItsRecovery() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        calls.ended.record(Self.userId, removed: true)
        let established = EstablishedCounter()
        // The tapped try's row is written; before its recovery runs, another account's marker write fails.
        calls.atNextWrite { Self.failOtherAccountsMarkerWrite(calls, store) }
        let mine = try session(access: "mat_a")
        let transport = try transport(calls, established: established) { _ in .session(mine) }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))

        let failure = await tappedSync(transport)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertEqual(calls.ended.state(Self.userId), .ended, "nothing recovers on an unconfirmed record")
        XCTAssertNil(calls.saved, "the row written at the ended state is removed")
        XCTAssertEqual(calls.endedRemovals, 1)
        XCTAssertEqual(established.value, 0)
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.url?.path == "/_matrix/client/v3/sync" })
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/logout"])
    }

    func testARecoveryOvertakenBeforeTheVaultReturnsIsNeitherAnnouncedNorSent() async throws {
        for sameAccount in [true, false] {
            let store = SwitchableEndedStore()
            let calls = Calls(store: store)
            calls.ended.record(Self.userId, removed: true)
            let established = EstablishedCounter()
            // The recovery committed under the vault lock; before the vault's save returns, this account's own
            // `403` or another account's failed marker write lands.
            calls.atNextSaved {
                if sameAccount {
                    calls.ended.end(Self.userId) { _ in calls.remove() }
                } else {
                    Self.failOtherAccountsMarkerWrite(calls, store)
                }
            }
            let mine = try session(access: "mat_a")
            let transport = try transport(calls, established: established) { _ in .session(mine) }
            URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))

            let failure = await tappedSync(transport)
            XCTAssertEqual(failure, .accessEnded, "same account: \(sameAccount)")
            XCTAssertEqual(established.value, 0)
            XCTAssertNil(calls.saved, "the unkept row goes")
            XCTAssertFalse(URLProtocolFixture.requests.contains { $0.url?.path == "/_matrix/client/v3/sync" })
            XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/logout"])
        }
    }

    func testNoBearerLeavesWhenAccessEndedOrTheRecordFailedAfterTheContextWasResolved() async throws {
        for sameAccount in [true, false] {
            let store = SwitchableEndedStore()
            let calls = Calls(store: store)
            calls.preload(try session(access: "mat_stored").encodeVaultData())
            calls.atNextEstablished {
                if sameAccount {
                    calls.ended.end(Self.userId) { _ in calls.remove() }
                } else {
                    Self.failOtherAccountsMarkerWrite(calls, store)
                }
            }
            let transport = try transport(calls) { _ in XCTFail("no exchange"); return .notOffered }
            URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
            do {
                _ = try await transport.syncWorkspace()
                XCTFail("nothing is sent")
            } catch {
                XCTAssertEqual(error, .accessEnded, "same account: \(sameAccount)")
            }
            XCTAssertTrue(URLProtocolFixture.requests.isEmpty, "no HTTP request at all")
            XCTAssertTrue(calls.requests.isEmpty)
        }
    }

    func testAClearAccountsRowWrittenAsAnotherAccountsMarkerWriteFailedIsRemovedAndNeverRestored() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        let answers = AnswerScript()
        answers.push(.success(.session(try session(access: "mat_a"))))
        // The clear account's row is sealed; right after, another account's marker write fails.
        calls.atNextWrite { Self.failOtherAccountsMarkerWrite(calls, store) }
        let transport = try transport(calls) { _ throws(MatrixClientFailure) in try answers.next() }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        do { _ = try await transport.syncWorkspace(); XCTFail() } catch { XCTAssertEqual(error, .accessEnded) }
        XCTAssertNil(calls.saved, "the logged-out row is removed")
        XCTAssertNil(calls.ended.state(Self.userId))
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/logout"])
        XCTAssertEqual(URLProtocolFixture.requests.first?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_a")

        // The record takes writes again: an untapped start finds no row to restore and exchanges afresh.
        store.failsSaves = false
        answers.push(.success(.session(try session(access: "mat_b"))))
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders,
                                         chunks: [Data(#"{"next_batch":"s2","rooms":{"join":{}}}"#.utf8)]))
        _ = try await transport.syncWorkspace()
        XCTAssertTrue(calls.ended.isPersisted)
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.value(forHTTPHeaderField: "Authorization") == "Bearer mat_a" },
                       "the logged-out session is never sent")
        XCTAssertEqual(URLProtocolFixture.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_b")
        XCTAssertEqual(calls.reasons, [.noSession, .noSession])
    }

    func testALosingTappedRecoveryIsLoggedOutWhenASiblings403NotARecoveryRefusedIt() async throws {
        let calls = Calls()
        calls.ended.record(Self.userId, removed: true)
        // The tapped try's seal is refused: a sibling's `403` (not a recovery) moved the account on first.
        let mine = try session(access: "mat_a")
        let transport = try transport(calls) { _ in
            calls.ended.end(Self.userId) { _ in calls.remove() }
            return .session(mine)
        }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        let failure = await tappedSync(transport)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/logout"])
        XCTAssertEqual(URLProtocolFixture.requests.first?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_a")
    }
}

// MARK: Round 3g

extension MatrixSessionExchangeClientSideTests {
    func testALosingRecoveryWhoseChannelClosedIsNeverLoggedOutOverTheWinnersDevice() async throws {
        let calls = Calls()
        calls.ended.record(Self.userId, removed: true)
        let ended = calls.ended.generation(Self.userId)
        let fence = SessionFence()
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        XCTAssertEqual(mine.deviceId, siblings.deviceId, "the exchange issues both for the same device")
        // While A's exchange is answered, sibling B's tapped recovery of the same device commits, and A's channel
        // closes before A reaches the vault.
        let transport = try transport(calls, fence: fence) { _ in
            calls.save((try? siblings.encodeVaultData()) ?? Data())
            XCTAssertNotNil(calls.ended.recovered(Self.userId, admission: MatrixAccountAdmission(
                generation: ended, memberTapped: true, wasEnded: true), deviceId: siblings.deviceId))
            fence.invalidate()
            return .session(mine)
        }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        let failure = await tappedSync(transport)
        XCTAssertEqual(failure, .signedOut)
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty, "no `/logout`: it would end B's device too")
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), siblings, "B's row stays")
        XCTAssertNil(calls.ended.state(Self.userId))
    }

    func testALosingSignInOnItsOwnDeviceIsLoggedOutWithoutTouchingTheWinner() async throws {
        let calls = Calls()
        calls.ended.record(Self.userId, removed: true)
        let ended = calls.ended.generation(Self.userId)
        let siblings = try session(access: "mat_b")
        // A's exchange is unavailable, so A's tap signs in on its own vault device; once that login answered,
        // sibling B's exchanged session (a `KDR` device) recovers the account before A's save.
        calls.atNextSaveStart {
            calls.save((try? siblings.encodeVaultData()) ?? Data())
            XCTAssertNotNil(calls.ended.recovered(Self.userId, admission: MatrixAccountAdmission(
                generation: ended, memberTapped: true, wasEnded: true), deviceId: siblings.deviceId))
        }
        let transport = try transport(calls) { _ in .unavailable }
        URLProtocolFixture.install(sequence: ssoAnswers + [.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)])])
        let failure = await tappedSync(transport)
        XCTAssertEqual(failure, .accessEnded, "the account moved past A's admission")
        XCTAssertEqual(calls.prompts, 1)
        let logouts = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/logout" }
        XCTAssertEqual(logouts.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer mtx_1"],
                       "the losing device is logged out, never left on the homeserver")
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.value(forHTTPHeaderField: "Authorization") == "Bearer mat_b" })
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), siblings, "B's row stays")
        XCTAssertNil(calls.ended.state(Self.userId))
    }

    func testASiblings403HeardWhileTheRoomIsResolvedStopsTheJoinAndTheSync() async throws {
        let calls = Calls()
        calls.preload(try session(access: "mat_stored").encodeVaultData())
        let transport = try transport(calls) { _ in XCTFail("no exchange"); return .notOffered }
        let gate = URLProtocolResponseGate()
        let rest = roomAnswers.dropFirst()
        URLProtocolFixture.install(sequence: [.gated(status: 200, data: Data(#"{"room_id":"!room:atelier.kodera.test"}"#.utf8),
                                                     gate: gate)] + rest)
        let orgId = Self.orgId, channelId = Self.channelId
        let bootstrap = Task { () -> MatrixClientFailure? in
            do throws(MatrixClientFailure) {
                _ = try await transport.bootstrapRoom(organisationId: orgId, channelId: channelId)
                return nil
            } catch { return error }
        }
        await gate.waitUntilStarted()
        // A sibling's `403` is recorded, and its removal completes, while the room is being resolved.
        XCTAssertTrue(calls.ended.end(Self.userId) { _ in calls.remove() })
        gate.release()
        let failure = await bootstrap.value
        XCTAssertEqual(failure, .accessEnded)
        let paths = URLProtocolFixture.requests.compactMap { $0.url?.path }
        XCTAssertEqual(paths.count, 1, "\(paths)")
        XCTAssertTrue(paths.first?.hasPrefix("/_matrix/client/v3/directory/room/") ?? false)
        XCTAssertFalse(paths.contains { $0.hasSuffix("/join") }, "no join")
        XCTAssertFalse(paths.contains("/_matrix/client/v3/sync"), "no sync")
    }
}

// MARK: Round 3h

extension MatrixSessionExchangeClientSideTests {
    func testAnAbandonedExchangeIsToldNotToLogOutADeviceASiblingsRecoveryOwns() async throws {
        let calls = Calls()
        calls.ended.record(Self.userId, removed: true)
        let ended = calls.ended.generation(Self.userId)
        let siblings = try session(access: "mat_b")
        let answers = LogoutAnswers()
        // The production exchange asks the request before it logs out a session that arrived after the channel
        // closed; here the sibling's recovery of the same device commits before that `200` arrives.
        let transport = try transport(calls) { request throws(MatrixClientFailure) in
            answers.record(request.shouldLogoutCancelled(Self.deviceId, "mat_x"))
            calls.save((try? siblings.encodeVaultData()) ?? Data())
            XCTAssertNotNil(calls.ended.recovered(Self.userId, admission: MatrixAccountAdmission(
                generation: ended, memberTapped: true, wasEnded: true), deviceId: siblings.deviceId))
            answers.record(request.shouldLogoutCancelled(Self.deviceId, "mat_x"))
            answers.record(request.shouldLogoutCancelled("DEVOTHER", "mat_x"))
            throw .signedOut
        }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        let failure = await tappedSync(transport)
        XCTAssertEqual(failure, .signedOut)
        XCTAssertEqual(answers.values, [true, false, true],
                       "logged out before the recovery and on another device; never over the winner's device")
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty, "no `/logout`")
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), siblings)
    }

    func testAnExchangeRetryAfterASiblings403SendsNothingMoreAndLeavesTheEndToThatSibling() async throws {
        let calls = Calls()
        let transport = try transport(calls) { request throws(MatrixClientFailure) in
            // The first submission goes ahead.
            try request.beforeSubmit?()
            // A sibling hears the `403` while this attempt waits out a `503`.
            XCTAssertTrue(calls.ended.end(Self.userId) { _ in calls.remove() })
            // The retry's check ends the attempt before an ID token or a `POST`.
            try request.beforeSubmit?()
            XCTFail("the retry is never submitted")
            return .unavailable
        }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        let failure = await tappedSync(transport)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertEqual(calls.requests.count, 1)
        XCTAssertEqual(calls.forgotten, 1, "only the sibling's removal")
        XCTAssertEqual(calls.accessEnded, 0, "the sibling that heard the `403` ends the account, not this attempt")
        XCTAssertEqual(calls.ended.state(Self.userId), .ended)
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
    }

    func testASyncQueuedBehindAnotherSendsNothingOnceASiblings403LandedWhileItWaited() async throws {
        let calls = Calls()
        calls.preload(try session(access: "mat_stored").encodeVaultData())
        let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse, protocolClass: URLProtocolFixture.self)
        let transport = try transport(calls, client: client) { _ in XCTFail("no exchange"); return .notOffered }
        let gate = URLProtocolResponseGate()
        let held = Data(#"{"next_batch":"s2"}"#.utf8)
        URLProtocolFixture.install(sequence: [.gated(status: 200, data: held, gate: gate)] + roomAnswers)
        // A room sync is in flight and holds the sync slot.
        let first = Task { () -> MatrixClientFailure? in
            do throws(MatrixClientFailure) {
                _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: nil)
                return nil
            } catch { return error }
        }
        await gate.waitUntilStarted()
        let orgId = Self.orgId, channelId = Self.channelId
        let bootstrap = Task { () -> MatrixClientFailure? in
            do throws(MatrixClientFailure) {
                _ = try await transport.bootstrapRoom(organisationId: orgId, channelId: channelId)
                return nil
            } catch { return error }
        }
        // The bootstrap resolved and joined the room, and now waits for the sync slot: observed in the slot's
        // own queue, not assumed after a delay.
        var waiting = 0
        for _ in 0..<2000 {
            waiting = await client.syncWaiterCount
            if waiting == 1 { break }
            try await Task.sleep(for: .milliseconds(5))
        }
        XCTAssertEqual(waiting, 1, "the bootstrap is queued inside the sync slot")
        XCTAssertEqual(URLProtocolFixture.requests.count, 3)
        // A sibling's `403` is recorded, and its removal completes, while the bootstrap is queued.
        XCTAssertTrue(calls.ended.end(Self.userId) { _ in calls.remove() })
        gate.release()
        _ = await first.value
        let failure = await bootstrap.value
        XCTAssertEqual(failure, .accessEnded)
        let syncs = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/sync" }
        XCTAssertEqual(syncs.count, 1, "only the sync that held the slot; the queued one sends nothing")
    }

    // MARK: Round 3i

    func testAThrowingSaveAfterASameDeviceRecoverySendsNoLogout() async throws {
        for sameDevice in [true, false] {
            let calls = Calls()
            calls.ended.record(Self.userId, removed: true)
            let ended = calls.ended.generation(Self.userId)
            let mine = try session(access: "mat_a")
            let siblingDevice = sameDevice ? mine.deviceId : "KDRZYXWVUTSRQPONMLKJIHGFEDCB"
            let siblings = try PersistedMatrixSession(homeserverOrigin: mine.homeserverOrigin, serverName: Self.server,
                userId: Self.userId, deviceId: siblingDevice, accessToken: "mat_b", refreshToken: "mar_b")
            // A's save fails once the vault lock is released, after sibling B's tapped recovery committed.
            calls.atNextSaveStart {
                calls.save((try? siblings.encodeVaultData()) ?? Data())
                XCTAssertNotNil(calls.ended.recovered(Self.userId, admission: MatrixAccountAdmission(
                    generation: ended, memberTapped: true, wasEnded: true), deviceId: siblings.deviceId))
            }
            calls.saveFails = true
            let transport = try transport(calls) { _ in .session(mine) }
            URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
            let failure = await tappedSync(transport)
            XCTAssertNotNil(failure)
            let logouts = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/logout" }
            if sameDevice {
                XCTAssertTrue(logouts.isEmpty, "no `/logout`: it would end B's device too")
            } else {
                XCTAssertEqual(logouts.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer mat_a"],
                               "a losing session on another device is still logged out")
            }
            XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), siblings)
        }
    }

    func testALateCleanupForAnOlderGenerationKeepsARecoveredSessionCached() async throws {
        let calls = Calls()
        calls.ended.record(Self.userId, removed: true)
        let ended = calls.ended.generation(Self.userId)
        let recovered = try session(access: "mat_new")
        let transport = try transport(calls) { _ in .session(recovered) }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]))
        let tapped = await tappedSync(transport)
        XCTAssertNil(tapped)
        XCTAssertGreaterThan(calls.ended.generation(Self.userId), ended, "the tapped recovery moved the account on")
        // The `403`'s cleanup runs only now: the recovered session is newer and stays.
        let dropped = await transport.forgetCachedSession(matchingServerName: Self.server, userId: Self.userId,
                                                          generationAtMost: ended)
        XCTAssertFalse(dropped)
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        await transport.logoutIfAuthenticated()
        let logouts = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/logout" }
        XCTAssertEqual(logouts.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer mat_new"],
                       "the sign-out still logs the recovered session out")
    }

    func testACleanupAtTheCachedGenerationStillDropsTheSession() async throws {
        let calls = Calls()
        let exchanged = try session()
        let transport = try transport(calls) { _ in .session(exchanged) }
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)
        let generation = calls.ended.generation(Self.userId)
        let dropped = await transport.forgetCachedSession(matchingServerName: Self.server, userId: Self.userId,
                                                          generationAtMost: generation)
        XCTAssertTrue(dropped)
    }

    func testAnUnavailableExchangeAfterASiblings403OpensNoSheetAndSendsNothing() async throws {
        let calls = Calls()
        let transport = try transport(calls) { _ in
            // A sibling hears the `403` (and removes the row) while this tapped exchange is in flight.
            XCTAssertTrue(calls.ended.end(Self.userId) { _ in calls.remove() })
            return .unavailable
        }
        URLProtocolFixture.install(sequence: ssoAnswers)
        let failure = await tappedSync(transport)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertEqual(calls.prompts, 0, "no sign-in sheet")
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty, "no discovery, `/login` or `/logout`")
    }

    func testASiblings403WhileTheSignInSheetIsOpenSendsNoLogin() async throws {
        let calls = Calls()
        calls.atNextPrompt { XCTAssertTrue(calls.ended.end(Self.userId) { _ in calls.remove() }) }
        let transport = try transport(calls) { _ in .unavailable }
        URLProtocolFixture.install(sequence: ssoAnswers)
        let failure = await tappedSync(transport)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertEqual(calls.prompts, 1)
        let paths = URLProtocolFixture.requests.compactMap { $0.url?.path }
        XCTAssertFalse(paths.contains("/_matrix/client/v3/login"), "\(paths)")
        XCTAssertFalse(paths.contains("/_matrix/client/v3/logout"), "\(paths)")
        XCTAssertNil(calls.saved)
    }

    func testForgettingAnotherAccountsSessionKeepsThisTransportsCache() async throws {
        let calls = Calls()
        let exchanged = try session()
        let transport = try transport(calls) { _ in .session(exchanged) }
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)
        let other = await transport.forgetCachedSession(matchingServerName: "annexe.kodera.test", userId: "@m:annexe.kodera.test")
        XCTAssertFalse(other)
        let sameServerOtherUser = await transport.forgetCachedSession(matchingServerName: Self.server,
                                                                      userId: "@someone:\(Self.server)")
        XCTAssertFalse(sameServerOtherUser)
        // Still cached: the next sync reuses it, with no exchange.
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s3"}"#.utf8)]))
        _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: nil)
        XCTAssertEqual(calls.requests.count, 1)
        let own = await transport.forgetCachedSession(matchingServerName: Self.server, userId: Self.userId)
        XCTAssertTrue(own)
    }

    // MARK: Round 3j

    func testA403sCleanupGetsItsOwnGenerationEvenWhenASiblingRecoveredBeforeItRan() async throws {
        let calls = Calls()
        let recovered = try session(access: "mat_new")
        let a = try transport(calls) { _ throws(MatrixClientFailure) -> MatrixExchangeResult in throw .accessEnded }
        let b = try transport(calls) { _ in XCTFail("B restores its own row"); return .notOffered }
        // A's record and removal returned and released the lock; before A's `onAccessEnded` runs, sibling B
        // finishes the removal's aftermath and commits its tapped recovery (generation 2).
        calls.atNextForget {
            XCTAssertEqual(calls.ended.state(Self.userId), .ended)
            let ended = calls.ended.generation(Self.userId)
            calls.save((try? recovered.encodeVaultData()) ?? Data())
            XCTAssertNotNil(calls.ended.recovered(Self.userId, admission: MatrixAccountAdmission(
                generation: ended, memberTapped: true, wasEnded: true), deviceId: recovered.deviceId))
        }
        let failure = await tappedSync(a)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertEqual(calls.ended.generation(Self.userId), 2)
        XCTAssertEqual(calls.endedGenerations, [1], "the generation the `403` was recorded at, not B's")

        // B uses its recovered session.
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]))
        let synced = await tappedSync(b)
        XCTAssertNil(synced)
        // A's delayed cleanup fires now, scoped to its own generation: B's cache stays.
        let endedGeneration = try XCTUnwrap(calls.endedGenerations.first ?? nil)
        let dropped = await b.forgetCachedSession(matchingServerName: Self.server, userId: Self.userId,
                                                  generationAtMost: endedGeneration)
        XCTAssertFalse(dropped)
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        await b.logoutIfAuthenticated()
        let logouts = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/logout" }
        XCTAssertEqual(logouts.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer mat_new"],
                       "the sign-out still logs B's recovered session out")
    }

    func testAFailedSaveWithNoPrior403NeverLogsOutASiblingsSessionOnTheSameDevice() async throws {
        for sameDevice in [true, false] {
            let calls = Calls()
            XCTAssertEqual(calls.ended.generation(Self.userId), 0, "no `403` at all")
            let mine = try session(access: "mat_a")
            let siblings = try PersistedMatrixSession(homeserverOrigin: mine.homeserverOrigin, serverName: Self.server,
                userId: Self.userId, deviceId: sameDevice ? mine.deviceId : "KDRZYXWVUTSRQPONMLKJIHGFEDCB",
                accessToken: "mat_b", refreshToken: "mar_b")
            let b = try transport(calls) { _ in .session(siblings) }
            let a = try transport(calls) { _ throws(MatrixClientFailure) -> MatrixExchangeResult in
                // While A's exchange is in flight, B stores its own session and syncs with it.
                do throws(MatrixClientFailure) {
                    _ = try await b.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: true,
                                             allowsInteractiveFallback: true)
                } catch {
                    XCTFail("B syncs: \(error)")
                }
                // Then A's own save throws.
                calls.saveFails = true
                return .session(mine)
            }
            URLProtocolFixture.install(sequence: [
                .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
                .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
            ])
            let failure = await tappedSync(a)
            XCTAssertNotNil(failure)
            XCTAssertEqual(calls.ended.generation(Self.userId), 0)
            let syncs = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/sync" }
            XCTAssertEqual(syncs.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer mat_b"])
            let logouts = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/logout" }
            if sameDevice {
                XCTAssertTrue(logouts.isEmpty, "no `/logout`: it would end B's device too")
            } else {
                XCTAssertEqual(logouts.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer mat_a"],
                               "a losing session on another device is still logged out")
            }
            XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), siblings, "B's row stays")
        }
    }

    func testASiblings403AfterDiscoveryButBeforeTheSheetOpensNoSheetAndSendsNoLogin() async throws {
        let calls = Calls()
        // The 403 lands on the third admission check after discovery: after the transport's own two checks
        // passed, while the request is on its way to the sheet.
        let checks = CheckCounter()
        calls.onAdmissionCheck {
            guard URLProtocolFixture.requests.contains(where: { $0.url?.path == "/.well-known/matrix/client" }) else {
                return
            }
            if checks.next() == 3 { XCTAssertTrue(calls.ended.end(Self.userId) { _ in calls.remove() }) }
        }
        let transport = try transport(calls) { _ in .unavailable }
        URLProtocolFixture.install(sequence: ssoAnswers)
        let failure = await tappedSync(transport)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertEqual(checks.value, 3)
        XCTAssertEqual(calls.prompts, 0, "no sign-in sheet")
        let paths = URLProtocolFixture.requests.compactMap { $0.url?.path }
        XCTAssertEqual(paths, ["/.well-known/matrix/client"], "no `/login` and no `/logout`")
        XCTAssertNil(calls.saved)
    }

    func testTheCheckBeforeTheSheetTravelsWithTheTaskToWhereTheSheetIsPresented() async throws {
        let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse, protocolClass: URLProtocolFixture.self)
        let checks = CheckCounter()
        let prompts = CheckCounter()
        URLProtocolFixture.install(sequence: ssoAnswers)
        do {
            _ = try await client.authenticateWithSso(
                homeserverOrigin: "https://atelier.kodera.test", serverName: Self.server, deviceId: Self.vaultDeviceId,
                expectedSubject: Self.subject,
                ssoAuthorizer: { request throws(MatrixClientFailure) -> MatrixSsoTokenGrant in
                    // As the production authorizer does, on the actor that presents, right before it presents.
                    try MatrixSsoPresentation.check()
                    _ = prompts.next()
                    return try MatrixRoomClient.consumeSsoCallbackURI("\(request.callbackURI)&loginToken=sso_tok",
                                                                     expectedState: request.state)
                },
                beforePresent: { () throws(MatrixClientFailure) in
                    // Holds on entry; a sibling's `403` lands before the presenter runs.
                    if checks.next() > 1 { throw .accessEnded }
                })
            XCTFail("no session")
        } catch {
            XCTAssertEqual(error, .accessEnded)
        }
        XCTAssertEqual(checks.value, 2)
        XCTAssertEqual(prompts.value, 0, "nothing presented")
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty, "no `/login`")
        // Outside a sign-in nothing is carried: the check passes.
        XCTAssertNoThrow(try MatrixSsoPresentation.check())
    }
}

// MARK: Round 3k

extension MatrixSessionExchangeClientSideTests {
    private struct WaitFailed: Error {}

    /// Waits until `condition` holds, for 5 seconds at most. Fails (and throws) at once when the awaited task
    /// already exited without it, or once the deadline passed: a lost race never hangs the suite.
    fileprivate static func waitUntil(_ what: String, exited: ExitFlag? = nil, file: StaticString = #filePath,
                                      line: UInt = #line, _ condition: @Sendable () -> Bool) async throws {
        let deadline = ContinuousClock.now + .seconds(5)
        while !condition() {
            if exited?.isSet == true, !condition() {
                XCTFail("\(what): the awaited task already exited", file: file, line: line)
                throw WaitFailed()
            }
            guard ContinuousClock.now < deadline else {
                XCTFail("\(what): not within 5 seconds", file: file, line: line)
                throw WaitFailed()
            }
            try await Task.sleep(for: .milliseconds(5))
        }
    }

    /// Runs `operation` on another task and waits for it here, synchronously, from inside a vault hook.
    private static func runAndWait(_ operation: @escaping @Sendable () async -> Void) {
        let done = DispatchSemaphore(value: 0)
        Task.detached {
            await operation()
            done.signal()
        }
        XCTAssertEqual(done.wait(timeout: .now() + 10), .success, "the sibling finished")
    }

    private static func tappedSyncDetached(_ transport: MatrixChannelConversationTransport) async -> MatrixClientFailure? {
        do throws(MatrixClientFailure) {
            _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: true,
                                             allowsInteractiveFallback: true)
            return nil
        } catch { return error }
    }

    private static func untappedSync(_ transport: MatrixChannelConversationTransport) async -> MatrixClientFailure? {
        do throws(MatrixClientFailure) {
            _ = try await transport.syncWorkspace()
            return nil
        } catch { return error }
    }

    private static func repairMarkerWrite(_ calls: Calls, _ store: SwitchableEndedStore) {
        store.failsSaves = false
        let other = MatrixAccessEndedAccounts.accountKey(issuer: "https://auth.kodera.test/realms/b",
                                                         serverName: Self.server, userId: Self.userId)
        calls.ended.record(other, removed: true)
        XCTAssertTrue(calls.ended.isPersisted, "a sibling repaired the record")
    }

    func testAnUntappedReaderBetweenAnUnkeptWriteAndItsCleanupNeverRestoresTheRow() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        let mine = try session(access: "mat_a")
        let a = try transport(calls) { _ in .session(mine) }
        let reader = try transport(calls) { _ in XCTFail("the reader never exchanges"); return .notOffered }
        // A's row is written; before `onSaved` runs, another account's marker write fails: A's row is stored
        // while the record is unconfirmed, and marked unkept under the vault lock.
        calls.atNextWrite { Self.failOtherAccountsMarkerWrite(calls, store) }
        let readerFailure = ReaderOutcome()
        calls.atNextUnkeptCleanup {
            // A found its row unkept and has not removed it yet. The record is repaired, and an untapped reader
            // is admitted and reads A's row.
            XCTAssertTrue(calls.ended.isUnkeptStoredSession(Self.userId, accessToken: "mat_a"))
            Self.repairMarkerWrite(calls, store)
            XCTAssertNotNil(calls.saved, "A's row is still there")
            Self.runAndWait { readerFailure.set(await Self.untappedSync(reader)) }
        }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])
        let failure = await tappedSync(a)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertEqual(readerFailure.value, .serviceUnavailable, "the reader stops, for this operation only")
        let bearers = URLProtocolFixture.requests.map { "\($0.url?.path ?? "") \($0.value(forHTTPHeaderField: "Authorization") ?? "")" }
        XCTAssertFalse(bearers.contains("/_matrix/client/v3/sync Bearer mat_a"), "A's unkept row is never used: \(bearers)")
        XCTAssertEqual(bearers, ["/_matrix/client/v3/logout Bearer mat_a"], "A's session is logged out")
        let dropped = await reader.forgetCachedSession(matchingServerName: Self.server, userId: Self.userId)
        XCTAssertFalse(dropped, "nothing was cached by the reader")
    }

    func testASiblingsRowStoredAfterTheRepairSurvivesAnUnkeptWritesCleanup() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        XCTAssertEqual(siblings.deviceId, mine.deviceId, "both on device D")
        XCTAssertEqual(calls.ended.generation(Self.userId), 0)
        // B read an empty slot and is exchanging; its answer waits until A's cleanup has started.
        let bAnswer = OneShotGate()
        let b = try transport(calls) { _ in
            await bAnswer.wait()
            return .session(siblings)
        }
        let a = try transport(calls) { _ in .session(mine) }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s3"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])
        let bExited = ExitFlag()
        let bSync = Task { [b] in
            defer { bExited.set() }
            return await MatrixSessionExchangeClientSideTests.tappedSyncDetached(b)
        }
        try await Self.waitUntil("B's exchange started", exited: bExited) { !calls.requests.isEmpty }
        calls.atNextWrite { Self.failOtherAccountsMarkerWrite(calls, store) }
        let bResult = ReaderOutcome()
        calls.atNextUnkeptCleanup {
            // After the repair, B stores (D, mat_b) at generation 0 and syncs with it.
            Self.repairMarkerWrite(calls, store)
            Self.runAndWait {
                bAnswer.open()
                bResult.set(await bSync.value)
            }
            XCTAssertNil(bResult.value, "B stored and synced")
            XCTAssertTrue(calls.ended.isUnkeptStoredSession(Self.userId, accessToken: "mat_a"),
                          "A's token stays marked: a reader holding a stale copy still refuses it")
            XCTAssertFalse(calls.ended.isUnkeptStoredSession(Self.userId, accessToken: "mat_b"), "B's row is kept")
        }
        let failure = await tappedSync(a)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertNil(calls.ended.state(Self.userId), "A's cleanup marks nothing pending")
        XCTAssertEqual(calls.ended.generation(Self.userId), 0)
        XCTAssertEqual(calls.endedRemovals, 0, "B's row is not removed")
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), siblings)
        let logouts = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/logout" }
        XCTAssertTrue(logouts.isEmpty, "no `/logout` for mat_a: it would end D, and B's session")
        // The next admission keeps B's row: an untapped reader restores and uses it.
        let reader = try transport(calls) { _ in XCTFail("B's row is restored"); return .notOffered }
        let read = await Self.untappedSync(reader)
        XCTAssertNil(read)
        let syncs = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/sync" }
        XCTAssertEqual(syncs.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer mat_b", "Bearer mat_b"])
    }

    func testASiblingNeverStoresOntoADeviceWhoseLogoutIsInFlight() async throws {
        let calls = Calls()
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        let a = try transport(calls) { _ throws(MatrixClientFailure) -> MatrixExchangeResult in
            // A's own save throws, with nothing stored on D yet: A's session is logged out.
            calls.saveFails = true
            return .session(mine)
        }
        let b = try transport(calls) { _ in .session(siblings) }
        let logout = URLProtocolResponseGate()
        URLProtocolFixture.install(sequence: [
            .gated(status: 200, data: Data("{}".utf8), gate: logout),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
        ])
        let aSync = Task { [a] in await MatrixSessionExchangeClientSideTests.tappedSyncDetached(a) }
        // A holds D's logout lease while its `/logout` is in flight.
        await logout.waitUntilStarted()
        XCTAssertTrue(calls.ended.hasActiveDeviceLogout(Self.userId, deviceId: mine.deviceId))
        calls.saveFails = false
        let bFailure = await tappedSync(b)
        XCTAssertNotNil(bFailure, "B's store is refused")
        XCTAssertEqual(calls.refusedSaves, 1)
        XCTAssertNil(calls.saved, "no doomed token committed onto D")
        logout.release()
        let aFailure = await aSync.value
        XCTAssertNotNil(aFailure)
        XCTAssertFalse(calls.ended.hasActiveDeviceLogout(Self.userId, deviceId: mine.deviceId), "the lease is finished")
        let bearers = URLProtocolFixture.requests.map { "\($0.url?.path ?? "") \($0.value(forHTTPHeaderField: "Authorization") ?? "")" }
        XCTAssertEqual(bearers, ["/_matrix/client/v3/logout Bearer mat_a"],
                       "one `/logout` for D, none for B's refused token, and B never syncs")
    }

    func testASiblings403RecordedOnAnotherQueueAfterTheSheetsAdmissionNeverStartsIt() async throws {
        let calls = Calls()
        calls.presentsLikeTheApp = true
        let transport = try transport(calls) { _ in .unavailable }
        // The sheet passed its admission (and is registered); before it starts, a sibling's `403` is recorded
        // on another queue.
        calls.atNextPresent {
            let recorded = DispatchSemaphore(value: 0)
            DispatchQueue(label: "sibling-403").async {
                let ended = calls.ended.endRecordingGeneration(Self.userId) { _ in calls.remove() }
                XCTAssertNotNil(ended.generation)
                recorded.signal()
            }
            XCTAssertEqual(recorded.wait(timeout: .now() + 5), .success)
        }
        URLProtocolFixture.install(sequence: ssoAnswers)
        let failure = await tappedSync(transport)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertEqual(calls.starts, 0, "no sheet started")
        XCTAssertEqual(calls.cancelledSheets, 1, "the lease was cancelled by the `403`")
        let paths = URLProtocolFixture.requests.compactMap { $0.url?.path }
        XCTAssertEqual(paths, ["/.well-known/matrix/client"], "no `/login`")

        // A `403` recorded once the sheet started cancels it.
        let started = Calls()
        started.presentsLikeTheApp = true
        let second = try self.transport(started) { _ in .unavailable }
        started.atNextPrompt {
            XCTAssertEqual(started.starts, 1)
            DispatchQueue(label: "sibling-403-late").sync {
                _ = started.ended.endRecordingGeneration(Self.userId) { _ in started.remove() }
            }
        }
        URLProtocolFixture.install(sequence: ssoAnswers)
        let late = await tappedSync(second)
        XCTAssertEqual(late, .accessEnded)
        XCTAssertEqual(started.cancelledSheets, 1, "the started sheet was cancelled")
        XCTAssertFalse(URLProtocolFixture.requests.contains { $0.url?.path == "/_matrix/client/v3/login" }, "no `/login`")
        // A sheet that ends normally leaves nothing registered: a later `403` cancels nothing.
        XCTAssertNoThrow(try MatrixSsoPresentation.begin().end())
    }
}

// MARK: Round 3l

extension MatrixSessionExchangeClientSideTests {
    private static func bearers() -> [String] {
        URLProtocolFixture.requests.map { "\($0.url?.path ?? "") \($0.value(forHTTPHeaderField: "Authorization") ?? "")" }
    }

    /// A stores (D, mat_a) while another account's marker write failed, so A's row is unkept and A claims its
    /// removal. B, admitted before, waits on its exchange; `between` runs B's store at the chosen point of A's
    /// cleanup, once the record was repaired.
    private func runUnkeptCleanupRacingASiblingsStore(
        _ calls: Calls, _ store: SwitchableEndedStore,
        hook: (Calls, @escaping @Sendable () -> Void) -> Void
    ) async throws -> (aFailure: MatrixClientFailure?, siblings: PersistedMatrixSession) {
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        XCTAssertEqual(siblings.deviceId, mine.deviceId, "both on device D")
        let bAnswer = OneShotGate()
        let b = try transport(calls) { _ in
            await bAnswer.wait()
            return .session(siblings)
        }
        let a = try transport(calls) { _ in .session(mine) }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s3"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])
        let bExited = ExitFlag()
        let bSync = Task { [b] in
            defer { bExited.set() }
            return await MatrixSessionExchangeClientSideTests.tappedSyncDetached(b)
        }
        try await Self.waitUntil("B's exchange started", exited: bExited) { !calls.requests.isEmpty }
        calls.atNextWrite { Self.failOtherAccountsMarkerWrite(calls, store) }
        let bResult = ReaderOutcome()
        hook(calls) {
            Self.repairMarkerWrite(calls, store)
            Self.runAndWait {
                bAnswer.open()
                bResult.set(await bSync.value)
            }
            XCTAssertNil(bResult.value, "B stored (D, mat_b) and synced")
        }
        let failure = await tappedSync(a)
        return (failure, siblings)
    }

    private func assertSiblingsRowSurvivesWithNoLogout(_ calls: Calls, siblings: PersistedMatrixSession) async throws {
        XCTAssertEqual(calls.unkeptFailuresRecorded, [false], "nothing is recorded over B's row")
        XCTAssertNil(calls.ended.state(Self.userId), "no pending removal")
        XCTAssertEqual(calls.ended.generation(Self.userId), 0)
        XCTAssertEqual(calls.endedRemovals, 0, "B's row is not removed")
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), siblings, "B's row survives")
        XCTAssertNil(calls.ended.beginDeviceLogout(Self.userId, deviceId: siblings.deviceId,
                                                   admission: MatrixAccountAdmission(generation: 0, memberTapped: true),
                                                   accessToken: "mat_a"),
                     "A's logout of D is never granted over B's row")
        XCTAssertFalse(Self.bearers().contains { $0.hasPrefix("/_matrix/client/v3/logout") }, "no `/logout`: \(Self.bearers())")
        // The next admission keeps B's row: an untapped reader restores and uses it.
        let reader = try transport(calls) { _ in XCTFail("B's row is restored"); return .notOffered }
        let read = await Self.untappedSync(reader)
        XCTAssertNil(read)
        let syncs = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/sync" }
        XCTAssertEqual(syncs.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer mat_b", "Bearer mat_b"])
    }

    func testAnUnkeptCleanupRefusedAfterASiblingsReplacementRecordsNothingAndLogsNothingOut() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        // A claimed the removal while the record was unconfirmed; the record is repaired and B stores its row
        // before A takes the vault lock: A's removal is refused there.
        let (failure, siblings) = try await runUnkeptCleanupRacingASiblingsStore(calls, store) { calls, between in
            calls.atNextUnkeptRemoval(between)
        }
        XCTAssertEqual(failure, .accessEnded)
        try await assertSiblingsRowSurvivesWithNoLogout(calls, siblings: siblings)
    }

    func testAnUnkeptCleanupTheKeychainRefusedAfterASiblingsReplacementRecordsNothingAndLogsNothingOut() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        // A's removal passed its check under the vault lock, then the Keychain refused the delete. Before A
        // records that failure, the record is repaired and B stores its row.
        let (failure, siblings) = try await runUnkeptCleanupRacingASiblingsStore(calls, store) { calls, between in
            calls.atNextUnkeptRemoval { calls.removeFails = true }
            calls.afterNextUnkeptRemovalLock {
                calls.removeFails = false
                between()
            }
        }
        XCTAssertEqual(failure, .accessEnded)
        try await assertSiblingsRowSurvivesWithNoLogout(calls, siblings: siblings)
    }

    func testARowRefusedByAMarkerWriteThatFailedAfterItsStoreIsNeverRestored() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        let mine = try session(access: "mat_a")
        let a = try transport(calls) { _ in .session(mine) }
        let reader = try transport(calls) { _ in XCTFail("the reader never exchanges"); return .notOffered }
        // A's row is stored with the record healthy; right after (still under the vault lock, before A
        // confirms), another account's marker write fails.
        calls.atNextSaved { Self.failOtherAccountsMarkerWrite(calls, store) }
        let readerFailure = ReaderOutcome()
        calls.atNextUnkeptCleanup {
            XCTAssertTrue(calls.ended.isUnkeptStoredSession(Self.userId, accessToken: "mat_a"),
                          "A's refused confirmation marked its row")
            Self.repairMarkerWrite(calls, store)
            XCTAssertNotNil(calls.saved, "A's row is still there")
            Self.runAndWait { readerFailure.set(await Self.untappedSync(reader)) }
        }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])
        let failure = await tappedSync(a)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertEqual(readerFailure.value, .serviceUnavailable, "the reader stops, for this operation only")
        XCTAssertFalse(Self.bearers().contains("/_matrix/client/v3/sync Bearer mat_a"), "\(Self.bearers())")
        XCTAssertEqual(Self.bearers(), ["/_matrix/client/v3/logout Bearer mat_a"], "A's session is logged out")
        let dropped = await reader.forgetCachedSession(matchingServerName: Self.server, userId: Self.userId)
        XCTAssertFalse(dropped, "nothing was cached by the reader")
    }

    func testAReaderHoldingAStaleUnkeptRowRefusesItEvenAfterASiblingStoredAHealthyRow() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        // B is admitted before anything fails and waits on its exchange.
        let bAnswer = OneShotGate()
        let b = try transport(calls) { _ in
            await bAnswer.wait()
            return .session(siblings)
        }
        let a = try transport(calls) { _ in .session(mine) }
        let reader = try transport(calls) { _ in XCTFail("the reader never exchanges"); return .notOffered }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])
        let bExited = ExitFlag()
        let bSync = Task { [b] in
            defer { bExited.set() }
            return await MatrixSessionExchangeClientSideTests.tappedSyncDetached(b)
        }
        try await Self.waitUntil("B's exchange started", exited: bExited) { !calls.requests.isEmpty }
        // A's row is stored while the record is unconfirmed: it is marked unkept.
        calls.atNextWrite { Self.failOtherAccountsMarkerWrite(calls, store) }
        let readerFailure = ReaderOutcome()
        let bResult = ReaderOutcome()
        calls.atNextUnkeptCleanup {
            Self.repairMarkerWrite(calls, store)
            // The reader reads A's row; before it checks that row, B stores its healthy row on D.
            calls.atNextRead {
                Self.runAndWait {
                    bAnswer.open()
                    bResult.set(await bSync.value)
                }
                XCTAssertNil(bResult.value, "B stored and synced")
            }
            Self.runAndWait { readerFailure.set(await Self.untappedSync(reader)) }
        }
        let failure = await tappedSync(a)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertEqual(readerFailure.value, .serviceUnavailable, "the stale copy of A's row is refused")
        XCTAssertFalse(Self.bearers().contains("/_matrix/client/v3/sync Bearer mat_a"), "\(Self.bearers())")
        let syncs = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/sync" }
        XCTAssertEqual(syncs.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer mat_b"])
        let dropped = await reader.forgetCachedSession(matchingServerName: Self.server, userId: Self.userId)
        XCTAssertFalse(dropped, "nothing was cached by the reader")
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), siblings, "B's row stays")
        XCTAssertFalse(Self.bearers().contains { $0.hasPrefix("/_matrix/client/v3/logout") }, "no `/logout` over D")
    }

    func testALosingTappedRecoveryAfterARepairedMarkerNeverLogsOutTheWinnersDevice() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        calls.ended.record(Self.userId, removed: true)
        let ended = calls.ended.generation(Self.userId)
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        XCTAssertEqual(siblings.deviceId, mine.deviceId, "both on device D")
        // Both tries are tapped at the same ended generation; B waits on its exchange.
        let bAnswer = OneShotGate()
        let b = try transport(calls) { _ in
            await bAnswer.wait()
            return .session(siblings)
        }
        let a = try transport(calls) { _ in .session(mine) }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])
        let bExited = ExitFlag()
        let bSync = Task { [b] in
            defer { bExited.set() }
            return await MatrixSessionExchangeClientSideTests.tappedSyncDetached(b)
        }
        try await Self.waitUntil("B's exchange started", exited: bExited) { !calls.requests.isEmpty }
        // A's write lands while another account's marker write failed: A's in-lock recovery is refused.
        calls.atNextWrite { Self.failOtherAccountsMarkerWrite(calls, store) }
        let bResult = ReaderOutcome()
        calls.atNextSaved {
            // The record is repaired before A confirms its row; B stores and recovers D before A's second
            // recovery call.
            Self.repairMarkerWrite(calls, store)
            calls.atNextRecovery {
                Self.runAndWait {
                    bAnswer.open()
                    bResult.set(await bSync.value)
                }
            }
        }
        let failure = await tappedSync(a)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertNil(bResult.value, "B recovered and synced")
        XCTAssertNil(calls.ended.state(Self.userId), "B's recovery stands")
        XCTAssertGreaterThan(calls.ended.generation(Self.userId), ended)
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), siblings, "B's row survives")
        XCTAssertEqual(calls.endedRemovals, 0)
        XCTAssertFalse(Self.bearers().contains { $0.hasPrefix("/_matrix/client/v3/logout") },
                       "no `/logout` for D: it would end B's session: \(Self.bearers())")
        let syncs = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/sync" }
        XCTAssertEqual(syncs.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer mat_b"])
    }

    /// As the exchange client handles a malformed `200` that carries a readable token and device: the logout
    /// is reserved through `shouldLogoutCancelled`, held until the exchange returned, and the answer is a
    /// protocol violation.
    private static func malformedAnswer(_ request: MatrixExchangeRequest, deviceId: String?,
                                        accessToken: String) async throws(MatrixClientFailure) -> MatrixExchangeResult {
        if request.shouldLogoutCancelled(deviceId, accessToken) {
            await MatrixRoomClient.logoutStandalone(homeserverOrigin: "https://atelier.kodera.test",
                                                    matrixAccessToken: accessToken, loopback: .refuse,
                                                    protocolClass: URLProtocolFixture.self)
        }
        throw .protocolViolation
    }

    func testASiblingNeverStoresOntoTheDeviceOfAMalformedAnswersLogoutInFlight() async throws {
        for readableDevice in [true, false] {
            let calls = Calls()
            let siblings = try session(access: "mat_b")
            let a = try transport(calls) { request throws(MatrixClientFailure) -> MatrixExchangeResult in
                try await Self.malformedAnswer(request, deviceId: readableDevice ? Self.deviceId : nil, accessToken: "mat_a")
            }
            let b = try transport(calls) { _ in .session(siblings) }
            let logout = URLProtocolResponseGate()
            URLProtocolFixture.install(sequence: [
                .gated(status: 200, data: Data("{}".utf8), gate: logout),
                .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
            ])
            let aSync = Task { [a] in await MatrixSessionExchangeClientSideTests.tappedSyncDetached(a) }
            await logout.waitUntilStarted()
            XCTAssertTrue(calls.ended.hasActiveDeviceLogout(Self.userId, deviceId: Self.deviceId))
            let bFailure = await tappedSync(b)
            XCTAssertNotNil(bFailure, "B's store is refused")
            XCTAssertEqual(calls.refusedSaves, 1, "device readable: \(readableDevice)")
            XCTAssertNil(calls.saved, "nothing committed onto D while its logout is in flight")
            logout.release()
            let aFailure = await aSync.value
            XCTAssertEqual(aFailure, .protocolViolation)
            XCTAssertFalse(calls.ended.hasActiveDeviceLogout(Self.userId, deviceId: Self.deviceId), "the lease is finished")
            let syncs = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/sync" }
            XCTAssertTrue(syncs.isEmpty, "B never syncs")
            XCTAssertEqual(URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/logout" }
                .first?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_a")
        }
    }

    func testAMalformedAnswersCleanupSkipsTheLogoutOfADeviceASiblingAlreadyStoredOn() async throws {
        let calls = Calls()
        let siblings = try session(access: "mat_b")
        let b = try transport(calls) { _ in .session(siblings) }
        let a = try transport(calls) { request throws(MatrixClientFailure) -> MatrixExchangeResult in
            // B stores its valid session on D first.
            do throws(MatrixClientFailure) {
                _ = try await b.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: true,
                                         allowsInteractiveFallback: true)
            } catch {
                XCTFail("B syncs: \(error)")
            }
            return try await Self.malformedAnswer(request, deviceId: Self.deviceId, accessToken: "mat_a")
        }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])
        let failure = await tappedSync(a)
        XCTAssertEqual(failure, .protocolViolation)
        XCTAssertEqual(Self.bearers(), ["/_matrix/client/v3/sync Bearer mat_b"], "no `/logout`: it would end B's device")
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), siblings, "B's device stays")
    }

    func testASessionIssuedBeforeADeviceLogoutFinishedIsNeverStoredButALaterAdmissionIs() async throws {
        let calls = Calls()
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        let fresh = try session(access: "mat_c")
        // B is admitted and Synapse issued its session on D; its delivery is delayed.
        let bAnswer = OneShotGate()
        let b = try transport(calls) { _ in
            await bAnswer.wait()
            return .session(siblings)
        }
        let a = try transport(calls) { _ throws(MatrixClientFailure) -> MatrixExchangeResult in
            // A's own save throws: A's session is logged out, which ends D.
            calls.saveFails = true
            return .session(mine)
        }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
        ])
        let bExited = ExitFlag()
        let bSync = Task { [b] in
            defer { bExited.set() }
            return await MatrixSessionExchangeClientSideTests.tappedSyncDetached(b)
        }
        try await Self.waitUntil("B's exchange started", exited: bExited) { !calls.requests.isEmpty }
        let aFailure = await tappedSync(a)
        XCTAssertNotNil(aFailure)
        XCTAssertFalse(calls.ended.hasActiveDeviceLogout(Self.userId, deviceId: Self.deviceId), "A's logout is over")
        calls.saveFails = false
        // B resumes: its session was issued before D's logout finished, so it is never stored.
        bAnswer.open()
        let bFailure = await bSync.value
        XCTAssertNotNil(bFailure, "B's store is refused")
        XCTAssertEqual(calls.refusedSaves, 1)
        XCTAssertNil(calls.saved, "B's session is not stored")
        let dropped = await b.forgetCachedSession(matchingServerName: Self.server, userId: Self.userId)
        XCTAssertFalse(dropped, "nor cached")
        XCTAssertFalse(Self.bearers().contains("/_matrix/client/v3/sync Bearer mat_b"), "nor synced: \(Self.bearers())")
        // A fresh operation admitted after that logout finished stores its session on D and syncs.
        let c = try transport(calls) { _ in .session(fresh) }
        let cFailure = await tappedSync(c)
        XCTAssertNil(cFailure)
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), fresh)
        let syncs = URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/sync" }
        XCTAssertEqual(syncs.map { $0.value(forHTTPHeaderField: "Authorization") }, ["Bearer mat_c"])
    }

    func testAnUnkeptMarkIsClearedOnlyByItsOwnWriterOrAVaultWipe() throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        let key = Self.userId
        let ended = calls.ended
        let admission = try XCTUnwrap(ended.admission(key, memberTapped: false) { _ in true })
        // A's row is stored while the record is unconfirmed.
        Self.failOtherAccountsMarkerWrite(calls, store)
        ended.sessionStored(key, deviceId: Self.deviceId, accessToken: "mat_a")
        XCTAssertTrue(ended.isUnkeptStoredSession(key, accessToken: "mat_a"))
        // The record is repaired and a sibling stores its healthy row: only that row's own mark could go.
        Self.repairMarkerWrite(calls, store)
        ended.sessionStored(key, deviceId: Self.deviceId, accessToken: "mat_b")
        XCTAssertFalse(ended.isUnkeptStoredSession(key, accessToken: "mat_b"))
        // A `403` drops the record of the stored row, and A's row is removed: A's mark stays throughout.
        XCTAssertNotNil(ended.endRecordingGeneration(key) { _ in true }.generation)
        ended.unkeptWriteRemoved(key, accessToken: "mat_a")
        XCTAssertTrue(ended.isUnkeptStoredSession(key, accessToken: "mat_a"), "a stale copy of A's row stays refused")
        XCTAssertFalse(ended.isUnkeptStoredSession(key, accessToken: "mat_b"))
        // A writer whose confirmation is refused marks its own row in the same step.
        XCTAssertFalse(ended.confirmStoredSession(key, admission: admission, accessToken: "mat_c"))
        XCTAssertTrue(ended.isUnkeptStoredSession(key, accessToken: "mat_c"))
        // A sign-out's wipe of the vault drops the issuer's marks.
        let issuerKey = MatrixAccessEndedAccounts.accountKey(issuer: "https://auth.kodera.test/realms/c",
                                                             serverName: Self.server, userId: Self.userId)
        Self.failOtherAccountsMarkerWrite(calls, store)
        ended.sessionStored(issuerKey, deviceId: Self.deviceId, accessToken: "mat_d")
        Self.repairMarkerWrite(calls, store)
        XCTAssertTrue(ended.isUnkeptStoredSession(issuerKey, accessToken: "mat_d"))
        XCTAssertTrue(ended.vaultWiped(issuer: "https://auth.kodera.test/realms/c"))
        XCTAssertFalse(ended.isUnkeptStoredSession(issuerKey, accessToken: "mat_d"))
        XCTAssertTrue(ended.isUnkeptStoredSession(key, accessToken: "mat_a"), "another issuer's marks stay")
    }

    func testASheetsStartAndARacing403OnAnotherQueueNeverInterleave() throws {
        let accounts = MatrixAccessEndedAccounts()
        let key = Self.userId
        let admission = try XCTUnwrap(accounts.admission(key, memberTapped: true) { _ in true })
        let lease = MatrixSsoPresentationLease()
        XCTAssertTrue(accounts.beginPresentation(key, admission: admission, lease: lease))
        let events = EventLog()
        lease.whenCancelled { events.append("cancelled") }
        let returned = DispatchSemaphore(value: 0)
        let started: Bool? = lease.performIfActive {
            DispatchQueue(label: "sibling-403").async {
                XCTAssertNotNil(accounts.endRecordingGeneration(key) { _ in true }.generation)
                events.append("403 returned")
                returned.signal()
            }
            // The `403` is recorded, but its cancellation waits until this start returned.
            let deadline = Date().addingTimeInterval(5)
            while accounts.generation(key) == admission.generation, Date() < deadline { Thread.sleep(forTimeInterval: 0.005) }
            XCTAssertGreaterThan(accounts.generation(key), admission.generation, "the `403` was recorded")
            XCTAssertEqual(returned.wait(timeout: .now() + 0.2), .timedOut, "its cancellation waits for the start")
            events.append("started")
            return true
        }
        XCTAssertEqual(started, true)
        XCTAssertEqual(returned.wait(timeout: .now() + 5), .success)
        XCTAssertEqual(events.entries, ["started", "cancelled", "403 returned"],
                       "the started sheet is cancelled by the `403` that raced it")

        // A `403` that completed on another queue before the start: nothing starts.
        let next = try XCTUnwrap(accounts.admission(key, memberTapped: true) { _ in true })
        let late = MatrixSsoPresentationLease()
        XCTAssertTrue(accounts.beginPresentation(key, admission: next, lease: late))
        DispatchQueue(label: "sibling-403-done").sync {
            _ = accounts.endRecordingGeneration(key) { _ in true }
        }
        XCTAssertNil(late.performIfActive { XCTFail("no sheet starts after the `403`") })
        XCTAssertTrue(late.isCancelled)
    }
}

// MARK: Round 3m

extension MatrixSessionExchangeClientSideTests {
    /// A second organisation on the same homeserver account: its own vault slot.
    private static let otherOrgId = "00000000-0000-4000-8000-000000000002"
    private static var otherSlot: String { slot(organisationId: otherOrgId) }
    /// Another Matrix device than D.
    private static let otherDeviceId = "KDREEEEEEEEEEEEEEEEEEEEEEEEEE"

    private static func syncAuthorizations() -> [String?] {
        URLProtocolFixture.requests.filter { $0.url?.path == "/_matrix/client/v3/sync" }
            .map { $0.value(forHTTPHeaderField: "Authorization") }
    }

    func testAMalformedAnswerWithNoReadableDeviceNeverLogsOutAfterASiblingStoredOnTheAccount() async throws {
        let calls = Calls()
        let siblings = try session(access: "mat_b")
        let b = try transport(calls) { _ in .session(siblings) }
        let a = try transport(calls) { request throws(MatrixClientFailure) -> MatrixExchangeResult in
            // B stores (D, mat_b) and syncs first; A's answer then carries mat_a and no readable device.
            do throws(MatrixClientFailure) {
                _ = try await b.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: true,
                                         allowsInteractiveFallback: true)
            } catch {
                XCTFail("B syncs: \(error)")
            }
            return try await Self.malformedAnswer(request, deviceId: nil, accessToken: "mat_a")
        }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s3"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])
        let failure = await tappedSync(a)
        XCTAssertEqual(failure, .protocolViolation)
        XCTAssertNil(calls.ended.beginDeviceLogout(Self.userId, deviceId: nil,
                                                   admission: MatrixAccountAdmission(generation: 0, memberTapped: true),
                                                   accessToken: "mat_a"),
                     "no logout of an unknown device is granted over B's row")
        XCTAssertFalse(Self.bearers().contains { $0.hasPrefix("/_matrix/client/v3/logout") }, "no `/logout`: \(Self.bearers())")
        XCTAssertFalse(calls.ended.hasActiveDeviceLogout(Self.userId, deviceId: Self.deviceId), "nothing is reserved")
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), siblings, "B's device stays")
        // B's device survives: an untapped reader restores B's row and syncs with it.
        let reader = try transport(calls) { _ in XCTFail("B's row is restored"); return .notOffered }
        let read = await Self.untappedSync(reader)
        XCTAssertNil(read)
        XCTAssertEqual(Self.syncAuthorizations(), ["Bearer mat_b", "Bearer mat_b"])
    }

    func testADelayedMalformedAnswerNeverLogsOutADeviceASiblingStoredOnAfterARecoveryOnAnotherDevice() async throws {
        let calls = Calls()
        let siblings = try session(access: "mat_b")
        // A is admitted at generation G (clear); its answer is delayed.
        let aAnswer = OneShotGate()
        let a = try transport(calls) { request throws(MatrixClientFailure) -> MatrixExchangeResult in
            await aAnswer.wait()
            return try await Self.malformedAnswer(request, deviceId: Self.deviceId, accessToken: "mat_a")
        }
        let b = try transport(calls) { _ in .session(siblings) }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])
        let aExited = ExitFlag()
        let aSync = Task { [a] in
            defer { aExited.set() }
            return await MatrixSessionExchangeClientSideTests.tappedSyncDetached(a)
        }
        try await Self.waitUntil("A's exchange started", exited: aExited) { !calls.requests.isEmpty }
        let admittedAt = calls.ended.generation(Self.userId)
        // The account ends, then a tapped try recovers it on device E.
        XCTAssertNotNil(calls.ended.endRecordingGeneration(Self.userId) { _ in calls.remove() }.generation)
        let tapped = try XCTUnwrap(calls.ended.admission(Self.userId, memberTapped: true) { _ in true })
        XCTAssertNotNil(calls.ended.recovered(Self.userId, admission: tapped, deviceId: Self.otherDeviceId))
        XCTAssertGreaterThan(calls.ended.generation(Self.userId), admittedAt)
        // B, admitted after the recovery, stores (D, mat_b) and syncs.
        let bFailure = await tappedSync(b)
        XCTAssertNil(bFailure, "B stored and synced")
        // A's delayed answer names D, with mat_a.
        aAnswer.open()
        let aFailure = await aSync.value
        XCTAssertNotNil(aFailure, "A's answer is never used")
        XCTAssertNil(calls.ended.beginDeviceLogout(Self.userId, deviceId: Self.deviceId,
                                                   admission: MatrixAccountAdmission(generation: admittedAt,
                                                                                     memberTapped: true),
                                                   accessToken: "mat_a"),
                     "no logout of D is granted over B's row, across generations")
        XCTAssertFalse(Self.bearers().contains { $0.hasPrefix("/_matrix/client/v3/logout") }, "no `/logout`: \(Self.bearers())")
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), siblings, "B's row stays")
        XCTAssertEqual(Self.syncAuthorizations(), ["Bearer mat_b"])
    }

    func testALosingTappedRecoveryInAnotherOrganisationsSlotKeepsItsRowUnkeptAndRemovesOnlyItsOwnSlot() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        calls.ended.record(Self.userId, removed: true)
        let ended = calls.ended.generation(Self.userId)
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        XCTAssertEqual(siblings.deviceId, mine.deviceId, "both on device D")
        // Both tries are tapped at the same ended generation, each in its own organisation's slot. B waits.
        let bAnswer = OneShotGate()
        let b = try transport(calls, organisationId: Self.otherOrgId) { _ in
            await bAnswer.wait()
            return .session(siblings)
        }
        let a = try transport(calls) { _ in .session(mine) }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])
        let bExited = ExitFlag()
        let bSync = Task { [b] in
            defer { bExited.set() }
            return await MatrixSessionExchangeClientSideTests.tappedSyncDetached(b)
        }
        try await Self.waitUntil("B's exchange started", exited: bExited) { !calls.requests.isEmpty }
        // A's write lands while another account's marker write failed: A's in-lock recovery is refused.
        calls.atNextWrite { Self.failOtherAccountsMarkerWrite(calls, store) }
        let bResult = ReaderOutcome()
        calls.atNextSaved {
            XCTAssertTrue(calls.ended.isUnkeptStoredSession(Self.userId, accessToken: "mat_a"))
            // The record is repaired; B stores in its own slot and recovers D before A's next recovery call.
            Self.repairMarkerWrite(calls, store)
            calls.atNextRecovery {
                Self.runAndWait {
                    bAnswer.open()
                    bResult.set(await bSync.value)
                }
            }
        }
        let failure = await tappedSync(a)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertNil(bResult.value, "B recovered and synced")
        XCTAssertNil(calls.ended.state(Self.userId), "B's recovery stands, with nothing pending")
        XCTAssertGreaterThan(calls.ended.generation(Self.userId), ended)
        XCTAssertTrue(calls.ended.isUnkeptStoredSession(Self.userId, accessToken: "mat_a"), "mat_a stays marked unkept")
        XCTAssertNil(calls.saved(in: Self.defaultSlot), "A's slot is removed: never restorable after a relaunch")
        XCTAssertEqual(calls.endedRemovals, 1)
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved(in: Self.otherSlot))), siblings,
                       "B's slot survives")
        XCTAssertFalse(Self.bearers().contains { $0.hasPrefix("/_matrix/client/v3/logout") },
                       "no `/logout` for D: it would end B's session: \(Self.bearers())")
        XCTAssertEqual(Self.syncAuthorizations(), ["Bearer mat_b"])
    }

    /// A's unkept row is stored while another account's marker write failed, and the Keychain refuses its
    /// removal; meanwhile the record is repaired and B stores (D, mat_b) in its own organisation's slot. Ends
    /// with A's slot owed a removal and B's row in place.
    private func keychainKeptUnkeptRowBesideASibling(_ calls: Calls, _ store: SwitchableEndedStore,
                                                     mine: PersistedMatrixSession,
                                                     siblings: PersistedMatrixSession) async throws {
        // B, in another organisation's slot, is admitted before anything fails and waits on its exchange.
        let bAnswer = OneShotGate()
        let b = try transport(calls, organisationId: Self.otherOrgId) { _ in
            await bAnswer.wait()
            return .session(siblings)
        }
        let a = try transport(calls) { _ in .session(mine) }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
        ])
        let bExited = ExitFlag()
        let bSync = Task { [b] in
            defer { bExited.set() }
            return await MatrixSessionExchangeClientSideTests.tappedSyncDetached(b)
        }
        try await Self.waitUntil("B's exchange started", exited: bExited) { !calls.requests.isEmpty }
        // A's row is stored while the record is unconfirmed: unkept, and A claims its removal.
        calls.atNextWrite { Self.failOtherAccountsMarkerWrite(calls, store) }
        let bResult = ReaderOutcome()
        // The Keychain refuses the delete of A's slot; before A records that, the record is repaired and B
        // stores (D, mat_b) in its own slot.
        calls.atNextUnkeptRemoval { calls.removeFails = true }
        calls.afterNextUnkeptRemovalLock {
            calls.removeFails = false
            Self.repairMarkerWrite(calls, store)
            Self.runAndWait {
                bAnswer.open()
                bResult.set(await bSync.value)
            }
        }
        let failure = await tappedSync(a)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertNil(bResult.value, "B stored and synced")
        XCTAssertEqual(calls.unkeptFailuresRecorded, [true], "A's failed removal is recorded for its own slot")
        XCTAssertEqual(calls.ended.state(Self.userId), .removalPending)
        XCTAssertNotNil(calls.saved(in: Self.defaultSlot), "the Keychain kept A's row")
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved(in: Self.otherSlot))), siblings)
        XCTAssertEqual(try store.load(), [MatrixAccessEndedAccounts.slotEntry(Self.userId, slot: Self.defaultSlot)],
                       "only A's slot is owed")
    }

    func testAnUnkeptRowTheKeychainKeptStaysPendingAcrossARelaunchWhileAnotherOrganisationsSlotSparesItsDevice() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        XCTAssertEqual(siblings.deviceId, mine.deviceId, "both on device D")
        try await keychainKeptUnkeptRowBesideASibling(calls, store, mine: mine, siblings: siblings)
        // A relaunch reads the pending removal back: A's row is removed before anything is restored.
        let relaunched = MatrixAccessEndedAccounts(store: store)
        XCTAssertEqual(relaunched.state(Self.userId), .removalPending)
        XCTAssertNil(relaunched.admission(Self.userId, memberTapped: false) { _ in false },
                     "nothing is admitted while A's removal is owed")
        // B's device D is spared: no logout of it, in this run or granted later over B's row.
        XCTAssertNil(calls.ended.beginDeviceLogout(Self.userId, deviceId: Self.deviceId,
                                                   admission: MatrixAccountAdmission(generation: 0, memberTapped: true),
                                                   accessToken: "mat_a"))
        XCTAssertFalse(Self.bearers().contains { $0.hasPrefix("/_matrix/client/v3/logout") },
                       "no `/logout` for D: \(Self.bearers())")
        XCTAssertEqual(Self.syncAuthorizations(), ["Bearer mat_b"])
    }

    func testARelaunchedRetryThroughASiblingsTransportRemovesOnlyTheOwedSlot() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        try await keychainKeptUnkeptRowBesideASibling(calls, store, mine: mine, siblings: siblings)
        // Relaunch with both rows still in the vault; B's organisation is the first opened.
        let relaunched = Calls(store: store)
        relaunched.preload(try XCTUnwrap(calls.saved(in: Self.defaultSlot)), slot: Self.defaultSlot)
        relaunched.preload(try XCTUnwrap(calls.saved(in: Self.otherSlot)), slot: Self.otherSlot)
        XCTAssertEqual(relaunched.ended.state(Self.userId), .removalPending)
        let opener = try transport(relaunched, organisationId: Self.otherOrgId) { _ in
            XCTFail("an ended account is never exchanged for without a tap")
            return .notOffered
        }
        let opened = await Self.untappedSync(opener)
        XCTAssertNotNil(opened, "the account ended: nothing is restored without a tap")
        XCTAssertNil(relaunched.saved(in: Self.defaultSlot), "A's owed row is removed")
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(relaunched.saved(in: Self.otherSlot))),
                       siblings, "B's row is never removed in its place")
        XCTAssertEqual(relaunched.forgotten, 1)
        XCTAssertEqual(relaunched.ended.state(Self.userId), .ended)
        XCTAssertEqual(try store.load(), [], "nothing is owed any more")
    }

    func testCompletingAnOwedSlotsRemovalInTheSameRunNeverLetsADelayedAnswerLogOutTheSiblingsDevice() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        let before = MatrixAccountAdmission(generation: 0, memberTapped: true)
        try await keychainKeptUnkeptRowBesideASibling(calls, store, mine: mine, siblings: siblings)
        // B's organisation opens first: A's owed row goes, B's stays.
        let opener = try transport(calls, organisationId: Self.otherOrgId) { _ in
            XCTFail("an ended account is never exchanged for without a tap")
            return .notOffered
        }
        _ = await Self.untappedSync(opener)
        XCTAssertNil(calls.saved(in: Self.defaultSlot))
        XCTAssertNotNil(calls.saved(in: Self.otherSlot))
        XCTAssertEqual(calls.ended.state(Self.userId), .ended)
        // Already while the account is ended, before any recovery: B's row is still in the vault, so a delayed
        // answer from before never logs out its device D.
        XCTAssertNil(calls.ended.beginDeviceLogout(Self.userId, deviceId: Self.deviceId, admission: before,
                                                   accessToken: "mat_x"),
                     "B's row on D is still in the vault while the account is ended")
        XCTAssertFalse(calls.ended.hasActiveDeviceLogout(Self.userId, deviceId: Self.deviceId))
        // A's tapped try recovers on another device E, in A's slot.
        let onE = try PersistedMatrixSession(homeserverOrigin: "https://atelier.kodera.test", serverName: Self.server,
                                             userId: Self.userId, deviceId: Self.otherDeviceId, accessToken: "mat_e",
                                             refreshToken: "mar_e")
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
        ])
        let a = try transport(calls) { _ in .session(onE) }
        let recovered = await tappedSync(a)
        XCTAssertNil(recovered, "A recovered on E")
        XCTAssertNil(calls.ended.state(Self.userId))
        // A delayed malformed answer from before names D: B's device is never logged out.
        XCTAssertNil(calls.ended.beginDeviceLogout(Self.userId, deviceId: Self.deviceId, admission: before,
                                                   accessToken: "mat_x"),
                     "B's row on D is still in the vault")
        XCTAssertFalse(Self.bearers().contains { $0.hasPrefix("/_matrix/client/v3/logout") },
                       "no `/logout`: \(Self.bearers())")
    }

    func testAWholeAccountRetryAfterA403OverAnOwedSlotRemovesEveryRowOfTheAccount() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        try await keychainKeptUnkeptRowBesideASibling(calls, store, mine: mine, siblings: siblings)
        // A `403` for the account while A's slot is owed: the Keychain keeps every row, and the removal owed is
        // now the whole account's.
        calls.removeFails = true
        XCTAssertFalse(calls.ended.end(Self.userId) { _ in calls.removeAllAccountRows() })
        calls.removeFails = false
        XCTAssertEqual(try store.load(), [Self.userId], "the whole account is owed")
        // Relaunch with both rows still in the vault; B's organisation is the first opened.
        let relaunched = Calls(store: store)
        relaunched.preload(try XCTUnwrap(calls.saved(in: Self.defaultSlot)), slot: Self.defaultSlot)
        relaunched.preload(try XCTUnwrap(calls.saved(in: Self.otherSlot)), slot: Self.otherSlot)
        XCTAssertEqual(relaunched.ended.state(Self.userId), .removalPending)
        let opener = try transport(relaunched, organisationId: Self.otherOrgId) { _ in
            XCTFail("an ended account is never exchanged for without a tap")
            return .notOffered
        }
        let beforeRelaunchSyncs = Self.syncAuthorizations()
        let opened = await Self.untappedSync(opener)
        XCTAssertNotNil(opened, "the account ended: nothing is restored without a tap")
        XCTAssertNil(relaunched.saved(in: Self.defaultSlot), "A's unkept row is removed too, not only B's")
        XCTAssertNil(relaunched.saved(in: Self.otherSlot), "B's row ended with the account")
        XCTAssertEqual(relaunched.ended.state(Self.userId), .ended)
        XCTAssertEqual(try store.load(), [], "the marker clears only once every row is gone")
        XCTAssertEqual(Self.syncAuthorizations(), beforeRelaunchSyncs, "nothing synced after the relaunch")
    }

    func testAnUnkeptRowWhoseSlotIsUnknownTurnsAnOwedSlotsRemovalIntoTheWholeAccounts() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        let mine = try session(access: "mat_a")
        let siblings = try session(access: "mat_b")
        try await keychainKeptUnkeptRowBesideASibling(calls, store, mine: mine, siblings: siblings)
        // A row whose slot is not known is found unkept while only A's slot is owed.
        let unknown = try session(access: "mat_u")
        calls.preload(try unknown.encodeVaultData(), slot: "")
        calls.ended.markUnkeptStoredSession(Self.userId, accessToken: "mat_u")
        XCTAssertFalse(calls.removeUnkept(MatrixAccountAdmission(generation: 0, memberTapped: false),
                                          accessToken: "mat_u", slot: ""),
                       "its removal is left to the account's")
        XCTAssertEqual(try store.load(), [Self.userId], "the whole account's removal is owed")
        // B's organisation opens first: every row goes, the unidentified one with them, before the account ends.
        let opener = try transport(calls, organisationId: Self.otherOrgId) { _ in
            XCTFail("an ended account is never exchanged for without a tap")
            return .notOffered
        }
        _ = await Self.untappedSync(opener)
        XCTAssertNil(calls.saved(in: ""), "the unidentified row is never left restorable")
        XCTAssertNil(calls.saved(in: Self.defaultSlot))
        XCTAssertNil(calls.saved(in: Self.otherSlot))
        XCTAssertEqual(calls.ended.state(Self.userId), .ended)
        XCTAssertEqual(try store.load(), [])
    }

    /// A's second recovery lost while the record was unconfirmed, so A claims its row's removal at the ended
    /// generation; before A takes the vault lock, the record is repaired and B recovers on D in its own slot.
    private func unkeptClaimRacedByASiblingsRecovery(keychainFails: Bool) throws -> (Calls, SwitchableEndedStore, Bool) {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        calls.ended.record(Self.userId, removed: true)
        let a = try XCTUnwrap(calls.ended.admission(Self.userId, memberTapped: true) { _ in true })
        let b = try XCTUnwrap(calls.ended.admission(Self.userId, memberTapped: true) { _ in true })
        Self.failOtherAccountsMarkerWrite(calls, store)
        // A's write: its recovery is refused while the record is unconfirmed, and its row is marked unkept.
        calls.save(try session(access: "mat_a").encodeVaultData(), slot: Self.defaultSlot)
        XCTAssertNil(calls.ended.recoverAndStoreSession(Self.userId, slot: Self.defaultSlot, deviceId: Self.deviceId,
                                                        accessToken: "mat_a", recovering: a))
        XCTAssertNil(calls.ended.recovered(Self.userId, admission: a, deviceId: Self.deviceId), "the second one too")
        let siblings = try session(access: "mat_b")
        calls.atNextUnkeptRemoval {
            Self.repairMarkerWrite(calls, store)
            calls.save(try! siblings.encodeVaultData(), slot: Self.otherSlot)
            XCTAssertNotNil(calls.ended.recoverAndStoreSession(Self.userId, slot: Self.otherSlot, deviceId: Self.deviceId,
                                                               accessToken: "mat_b", recovering: b))
            calls.removeFails = keychainFails
        }
        let removed = calls.removeUnkept(a, accessToken: "mat_a", slot: Self.defaultSlot)
        calls.removeFails = false
        XCTAssertNotNil(calls.saved(in: Self.otherSlot), "B's slot is never touched")
        XCTAssertNil(calls.ended.beginDeviceLogout(Self.userId, deviceId: Self.deviceId, admission: a, accessToken: "mat_a"),
                     "no logout of D over B's recovery")
        return (calls, store, removed)
    }

    func testAnUnkeptRowWhoseClaimASiblingsRecoveryOvertookIsStillRemovedFromItsOwnSlot() throws {
        let (calls, _, removed) = try unkeptClaimRacedByASiblingsRecovery(keychainFails: false)
        XCTAssertTrue(removed, "A's own unkept row goes, under the vault lock")
        XCTAssertNil(calls.saved(in: Self.defaultSlot))
        XCTAssertNil(calls.ended.state(Self.userId), "B's recovery stands")
        XCTAssertEqual(Self.bearers().filter { $0.hasPrefix("/_matrix/client/v3/logout") }, [])
    }

    func testAnUnkeptRowWhoseClaimASiblingsRecoveryOvertookIsOwedWhenTheKeychainKeepsIt() throws {
        let (calls, store, removed) = try unkeptClaimRacedByASiblingsRecovery(keychainFails: true)
        XCTAssertFalse(removed)
        XCTAssertEqual(calls.unkeptFailuresRecorded, [true], "the failed removal of A's slot is recorded")
        XCTAssertEqual(calls.ended.state(Self.userId), .removalPending)
        XCTAssertEqual(try store.load(), [MatrixAccessEndedAccounts.slotEntry(Self.userId, slot: Self.defaultSlot)])
        // A relaunch removes A's row, and only it, before anything is restored.
        let relaunched = MatrixAccessEndedAccounts(store: store)
        XCTAssertNil(relaunched.admission(Self.userId, memberTapped: false) { _, owed in
            calls.remove(slot: owed ?? Self.otherSlot)
        })
        XCTAssertNil(calls.saved(in: Self.defaultSlot), "A's row never restorable")
        XCTAssertNotNil(calls.saved(in: Self.otherSlot), "B's row stays")
        XCTAssertEqual(relaunched.state(Self.userId), .ended)
    }

    func testARowWhoseEndedAccountDidNotRecoverIsNeverRestoredBeforeItsWriterMarksIt() async throws {
        let store = SwitchableEndedStore()
        let calls = Calls(store: store)
        calls.ended.record(Self.userId, removed: true)
        let b = try XCTUnwrap(calls.ended.admission(Self.userId, memberTapped: true) { _ in true })
        let mine = try session(access: "mat_a")
        let a = try transport(calls) { _ in .session(mine) }
        URLProtocolFixture.install(sequence: [
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2"}"#.utf8)]),
        ])
        let siblingsRow = try session(access: "mat_b").encodeVaultData()
        let restorer = try transport(calls) { _ in
            XCTFail("the reader never exchanges")
            return .notOffered
        }
        // Right after A's write, before its recovery is asked: the record is unconfirmed and then repaired by
        // other accounts, and B (admitted at the same ended generation) recovers on D in its own slot.
        calls.atNextWrite {
            Self.failOtherAccountsMarkerWrite(calls, store)
            Self.repairMarkerWrite(calls, store)
            calls.save(siblingsRow, slot: Self.otherSlot)
            XCTAssertNotNil(calls.ended.recoverAndStoreSession(Self.userId, slot: Self.otherSlot, deviceId: Self.deviceId,
                                                               accessToken: "mat_b", recovering: b))
        }
        let reader = ReaderOutcome()
        calls.atNextSaved {
            // Still under the vault lock: A's row is already marked, with the record healthy.
            XCTAssertTrue(calls.ended.isPersisted)
            XCTAssertTrue(calls.ended.isUnkeptStoredSession(Self.userId, accessToken: "mat_a"))
            // Once the lock is released, before A's writer marks anything itself, a reader of A's slot runs.
            calls.atNextRecovery {
                Self.runAndWait { reader.set(await Self.untappedSync(restorer)) }
            }
        }
        let failure = await tappedSync(a)
        XCTAssertEqual(failure, .accessEnded)
        XCTAssertEqual(reader.value, .serviceUnavailable, "A's row is refused")
        XCTAssertFalse(Self.syncAuthorizations().contains("Bearer mat_a"), "never synced with A's token")
        XCTAssertNil(calls.saved(in: Self.defaultSlot), "A's row is removed from its own slot")
        XCTAssertNotNil(calls.saved(in: Self.otherSlot))
    }
}

/// Set once the task it was given to has exited.
private final class ExitFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var exited = false
    var isSet: Bool { lock.withLock { exited } }
    func set() { lock.withLock { exited = true } }
}

private final class EventLog: @unchecked Sendable {
    private let lock = NSLock()
    private var log: [String] = []
    var entries: [String] { lock.withLock { log } }
    func append(_ entry: String) { lock.withLock { log.append(entry) } }
}

private final class ReaderOutcome: @unchecked Sendable {
    private let lock = NSLock()
    private var outcome: MatrixClientFailure??
    func set(_ value: MatrixClientFailure?) { lock.withLock { outcome = .some(value) } }
    var value: MatrixClientFailure? { lock.withLock { outcome ?? nil } }
}

/// Opened once, from any thread; every waiter (before or after) goes on.
private final class OneShotGate: @unchecked Sendable {
    private let lock = NSLock()
    private var opened = false
    private var waiters: [CheckedContinuation<Void, Never>] = []
    func wait() async {
        await withCheckedContinuation { continuation in
            let now: Bool = lock.withLock {
                if opened { return true }
                waiters.append(continuation)
                return false
            }
            if now { continuation.resume() }
        }
    }
    func open() {
        let all: [CheckedContinuation<Void, Never>] = lock.withLock {
            opened = true
            defer { waiters = [] }
            return waiters
        }
        all.forEach { $0.resume() }
    }
}

private final class LogoutAnswers: @unchecked Sendable {
    private let lock = NSLock()
    private var recorded: [Bool] = []
    func record(_ value: Bool) { lock.withLock { recorded.append(value) } }
    var values: [Bool] { lock.withLock { recorded } }
}

private final class CheckCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0
    var value: Int { lock.withLock { count } }
    func next() -> Int { lock.withLock { count += 1; return count } }
}

private final class EstablishedCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0
    var value: Int { lock.withLock { count } }
    func increment() { lock.withLock { count += 1 } }
}

/// A pending-removal record whose writes can be made to fail.
private final class SwitchableEndedStore: MatrixAccessEndedStore, @unchecked Sendable {
    private let lock = NSLock()
    private var keys: Set<String> = []
    private var _failsSaves = false
    var failsSaves: Bool {
        get { lock.withLock { _failsSaves } }
        set { lock.withLock { _failsSaves = newValue } }
    }
    func load() throws -> Set<String> { lock.withLock { keys } }
    func save(_ keys: Set<String>) throws {
        try lock.withLock {
            if _failsSaves { throw CocoaError(.fileWriteNoPermission) }
            self.keys = keys
        }
    }
}

/// Holds the member's subject until the test opens it (from the start, or once `hold()` was called).
private actor SubjectGate {
    private(set) var entered = false
    private var opened: Bool
    private var waiters: [CheckedContinuation<Void, Never>] = []
    init(holding: Bool = true) { opened = !holding }
    func hold() { opened = false; entered = false }
    func wait() async {
        if opened { return }
        entered = true
        await withCheckedContinuation { waiters.append($0) }
    }
    func open() {
        opened = true
        waiters.forEach { $0.resume() }
        waiters = []
    }
}

/// The exchanger's answers, in order; the last one repeats.
private final class AnswerScript: @unchecked Sendable {
    private let lock = NSLock()
    private var answers: [Result<MatrixExchangeResult, MatrixClientFailure>] = []
    func push(_ answer: Result<MatrixExchangeResult, MatrixClientFailure>) { lock.withLock { answers = [answer] } }
    func next() throws(MatrixClientFailure) -> MatrixExchangeResult {
        let answer = lock.withLock { answers.first }
        guard let answer else { throw .protocolViolation }
        return try answer.get()
    }
}
