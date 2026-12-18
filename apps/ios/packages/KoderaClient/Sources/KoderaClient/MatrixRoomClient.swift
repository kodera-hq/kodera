import CryptoKit
import Foundation
import KoderaDomain

public enum MatrixClientFailure: Error, Equatable, Sendable {
    case invalidInput
    case plaintextForbidden
    case protocolViolation
    case unauthorized
    case deviceDeleted
    case forbidden
    case notFound
    case rateLimited
    case payloadTooLarge
    case serviceUnavailable
    case signedOut
    case signedOutNotWiped
    case identityUnavailable
    case transport(TransportFailure)
    /// The Matrix session exchange answered `403`: this homeserver ended the member's access. Terminal for that
    /// homeserver only; its stored session and pushers are removed, the Core session is untouched.
    case accessEnded
    /// The exchange is not offered or unavailable, and the sign-in sheet may stand in for it on this platform,
    /// but only once the member asks ("Open messages" or Try again). Nothing opened by itself.
    case interactionRequired
}

/// Thread-safe session/owner generation fence checked before and after every Matrix HTTP exchange,
/// cancelling active network tasks immediately on sign-out, organisation switch, or teardown.
public final class SessionFence: @unchecked Sendable {
    private static let counterLock = NSLock()
    nonisolated(unsafe) private static var nextGeneration: UInt64 = 0

    public let generation: UInt64
    private let lock = NSLock()
    private var invalidated = false
    private var cancelHandlers: [UUID: @Sendable () -> Void] = [:]

    public init() {
        self.generation = Self.counterLock.withLock {
            Self.nextGeneration &+= 1
            return Self.nextGeneration
        }
    }

    public var isInvalidated: Bool {
        lock.withLock { invalidated }
    }

    public func checkActive() throws(MatrixClientFailure) {
        if isInvalidated {
            throw .signedOut
        }
    }

    public func registerCancellation(_ handler: @escaping @Sendable () -> Void) -> UUID? {
        let state: (UUID?, Bool) = lock.withLock {
            if invalidated { return (nil, true) }
            let token = UUID()
            cancelHandlers[token] = handler
            return (token, false)
        }
        if state.1 {
            handler()
            return nil
        }
        return state.0
    }

    /// How many cancellation handlers are registered and not yet run or unregistered.
    public var registeredCancellationCount: Int { lock.withLock { cancelHandlers.count } }

    public func unregisterCancellation(_ token: UUID?) {
        guard let token else { return }
        _ = lock.withLock { cancelHandlers.removeValue(forKey: token) }
    }

    public func invalidate() {
        let handlers: [@Sendable () -> Void] = lock.withLock {
            guard !invalidated else { return [] }
            invalidated = true
            let list = Array(cancelHandlers.values)
            cancelHandlers.removeAll()
            return list
        }
        for handler in handlers {
            handler()
        }
    }
}

/// Synapse OIDC SSO redirect request targeting `{homeserverOrigin}/_matrix/client/v3/login/sso/redirect?redirectUrl=...`.
public struct MatrixSsoRedirectRequest: Equatable, Sendable {
    public let homeserverOrigin: String
    public let ssoRedirectURL: URL
    public let callbackURI: String
    public let state: String

    public init(homeserverOrigin: String, ssoRedirectURL: URL, callbackURI: String, state: String) {
        self.homeserverOrigin = homeserverOrigin
        self.ssoRedirectURL = ssoRedirectURL
        self.callbackURI = callbackURI
        self.state = state
    }
}

/// Verified single-use `loginToken` extracted from the Synapse SSO callback with `loginToken` and `state` stripped.
public struct MatrixSsoTokenGrant: Equatable, Sendable {
    public let loginToken: String
    public let redactedCallbackURI: String

    public init(loginToken: String, redactedCallbackURI: String) {
        self.loginToken = loginToken
        self.redactedCallbackURI = redactedCallbackURI
    }
}

/// Injectable Synapse SSO authorizer seam (backed in production by `KoderaAuth` browser authentication).
public typealias MatrixSsoAuthorizer = @Sendable (MatrixSsoRedirectRequest) async throws(MatrixClientFailure) -> MatrixSsoTokenGrant

/// The check an authorizer runs right before it presents the sign-in sheet, on the actor that presents it
/// (`authenticateWithSso`'s `beforePresent`, carried with the task): a sibling's `403` that lands while the
/// request hops there still opens no sheet.
public enum MatrixSsoPresentation {
    /// The reason the sheet must not be presented now, `nil` while it may be.
    @TaskLocal public static var refusal: (@Sendable () -> MatrixClientFailure?)?

    /// Admits the sheet and registers it to be cancelled, as one step (`authenticateWithSso`'s
    /// `beginPresentation`, carried with the task): `nil` while it may be presented. Once admitted, a sibling's
    /// `403` recorded later, from any thread, cancels the lease.
    @TaskLocal public static var admit: (@Sendable (MatrixSsoPresentationLease) -> MatrixClientFailure?)?

    /// Throws when the sheet must not be presented now.
    public static func check() throws(MatrixClientFailure) {
        if let failure = refusal?() { throw failure }
    }

    /// Checks and admits the sheet atomically, before anything is presented, and returns its lease: the
    /// presenter skips the sheet once the lease is cancelled, and cancels a sheet already shown when it is.
    /// The caller ends the lease once the sheet is done.
    public static func begin() throws(MatrixClientFailure) -> MatrixSsoPresentationLease {
        try check()
        let lease = MatrixSsoPresentationLease()
        if let failure = admit?(lease) { throw failure }
        return lease
    }
}

/// One admitted sign-in sheet (`MatrixSsoPresentation.begin`): cancelled, from any thread, once the admission
/// it was begun under no longer holds. Its hook runs once, outside every lock.
public final class MatrixSsoPresentationLease: @unchecked Sendable {
    private let lock = NSLock()
    private var cancelled = false
    private var hook: (@Sendable () -> Void)?
    private var release: (@Sendable () -> Void)?

    public init() {}

    public var isCancelled: Bool { lock.withLock { cancelled } }

    /// Runs `body` only while the lease is not cancelled, as one step with that check: a `cancel()` from any
    /// thread waits until `body` returned, so a sheet started here is always seen by the cancellation that
    /// follows. `nil` when the lease was already cancelled (`body` did not run). `body` must not call back into
    /// this lease.
    public func performIfActive<T>(_ body: () -> T) -> T? {
        lock.withLock {
            guard !cancelled else { return nil }
            return body()
        }
    }

    /// Runs `hook` once the lease is cancelled; at once when it already is.
    public func whenCancelled(_ hook: @escaping @Sendable () -> Void) {
        let now: Bool = lock.withLock {
            guard !cancelled else { return true }
            self.hook = hook
            return false
        }
        if now { hook() }
    }

    public func cancel() {
        let hook: (@Sendable () -> Void)? = lock.withLock {
            guard !cancelled else { return nil }
            cancelled = true
            defer { self.hook = nil }
            return self.hook
        }
        hook?()
    }

    /// The sheet is done: the lease is no longer registered.
    public func end() {
        let release: (@Sendable () -> Void)? = lock.withLock {
            defer { self.release = nil }
            return self.release
        }
        release?()
    }

    func onEnd(_ release: @escaping @Sendable () -> Void) { lock.withLock { self.release = release } }
}

/// A reserved logout of one Matrix device (`MatrixAccessEndedAccounts.beginDeviceLogout`): finished once the
/// logout is over, after which a session may be stored onto that device again.
public final class MatrixDeviceLogoutLease: @unchecked Sendable {
    private let lock = NSLock()
    private var release: (@Sendable () -> Void)?

    /// `release` runs once, at `finish`. Without one the lease reserves nothing.
    public init(release: (@Sendable () -> Void)? = nil) {
        self.release = release
    }

    public func finish() {
        let release: (@Sendable () -> Void)? = lock.withLock {
            defer { self.release = nil }
            return self.release
        }
        release?()
    }
}

/// Why the transport asks for an exchanged session.
public enum MatrixExchangeReason: Equatable, Sendable {
    /// No usable session is stored for this homeserver.
    case noSession
    /// Synapse refused the stored session's refresh token: a silent re-exchange with a fresh ID token.
    case refreshRefused
    case periodicRenewal
}

/// What one exchange attempt came to (SRV-ADR-0027 "Availability and fallback").
public enum MatrixExchangeResult: Equatable, Sendable {
    /// A checked session for this homeserver, not stored yet.
    case session(PersistedMatrixSession)
    /// Core advertises no usable URL, or could not be read. With the exchange on, the transport treats it as
    /// `.unavailable`: the sign-in sheet only behind the member's action and where the platform supports it.
    case notOffered
    /// The advertised endpoint is unavailable (`3xx`, `404`, `405`, a persistent `502`/`503`/`504`, or
    /// `409` after its one retry): the interactive fallback, only behind the member's own action.
    case unavailable
}

/// Set once by a pre-send gate (an exchange's `beforeSubmit`, a queued sync's `beforeRequest`) that stopped
/// the request, so the transport tells that stop apart from a failure the request itself received.
private final class ExchangeStopFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var value = false
    func set() { lock.withLock { value = true } }
    var isSet: Bool { lock.withLock { value } }
}

/// The device logouts an abandoned exchange reserved (`shouldLogoutCancelled`), finished once it returned.
private final class DeviceLogoutLeases: @unchecked Sendable {
    private let lock = NSLock()
    private var leases: [MatrixDeviceLogoutLease] = []
    func add(_ lease: MatrixDeviceLogoutLease) { lock.withLock { leases.append(lease) } }
    func finishAll() {
        let all: [MatrixDeviceLogoutLease] = lock.withLock { defer { leases = [] }; return leases }
        for lease in all { lease.finish() }
    }
}

/// One exchange the transport asks for: the homeserver and member it must be for, both derived from the
/// workspace's resolved tenant.
public struct MatrixExchangeRequest: Equatable, Sendable {
    public let reason: MatrixExchangeReason
    /// `{tenant slug}.{matrix domain}`.
    public let serverName: String
    /// `@{sub}:{serverName}`.
    public let expectedUserId: String
    /// Asked for a valid `200` session that arrived after the attempt was abandoned (channel closed, task
    /// cancelled), with its device ID and access token: `false` when a sibling's session on that same device
    /// already owns the account (a recovery, or a session stored at the same generation with another token),
    /// so a logout would end the sibling's device too. The session is then dropped without a logout.
    /// Also asked before a malformed answer's readable token is logged out, with its device when that was
    /// readable (`nil` otherwise): `true` reserves the device (every device of the account when `nil`) until
    /// the exchange returned.
    public let shouldLogoutCancelled: @Sendable (_ deviceId: String?, _ accessToken: String) -> Bool
    /// Run before every ID token is asked for and again before every `POST`, including retries. An authority
    /// change or a sibling's `403` stops the attempt before anything more is sent.
    public let beforeSubmit: (@Sendable () throws(MatrixClientFailure) -> Void)?

    public init(reason: MatrixExchangeReason, serverName: String, expectedUserId: String,
                shouldLogoutCancelled: @escaping @Sendable (_ deviceId: String?, _ accessToken: String) -> Bool = { _, _ in true },
                beforeSubmit: (@Sendable () throws(MatrixClientFailure) -> Void)? = nil) {
        self.reason = reason
        self.serverName = serverName
        self.expectedUserId = expectedUserId
        self.shouldLogoutCancelled = shouldLogoutCancelled
        self.beforeSubmit = beforeSubmit
    }

    /// The homeserver, member and reason; the hooks are the caller's and never compared.
    public static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.reason == rhs.reason && lhs.serverName == rhs.serverName && lhs.expectedUserId == rhs.expectedUserId
    }
}

/// The Matrix session exchange seam (backed in production by `KoderaAuth`). Terminal answers throw:
/// `.accessEnded` (`403`, this homeserver only), `.rateLimited` (`429`, or a wait the endpoint asked for that
/// is not over), `.identityUnavailable` (`401` twice, or no fresh ID token); none of them falls back.
public typealias MatrixSessionExchanger = @Sendable (MatrixExchangeRequest) async throws(MatrixClientFailure) -> MatrixExchangeResult

/// Where `MatrixAccessEndedAccounts` keeps the accounts whose stored session could not be removed yet, so a
/// relaunch holds them back before anything is read from the vault. Account keys only (issuer, server name
/// and user ID): never a token or any other secret.
public protocol MatrixAccessEndedStore: Sendable {
    /// The kept keys; empty only when nothing was ever kept. A record that cannot be read or decoded throws:
    /// it is never taken for an empty one.
    func load() throws -> Set<String>
    /// Keeps exactly `keys`. Every failure throws; the record in memory still holds the accounts back, and the
    /// write is retried before anything is admitted.
    func save(_ keys: Set<String>) throws
}

/// `MatrixAccessEndedStore` as one small JSON file, excluded from backups and readable only once the device
/// was first unlocked. Production keeps it under Application Support; tests pass their own directory.
public struct FileMatrixAccessEndedStore: MatrixAccessEndedStore {
    public static let fileName = "matrix-access-ended.json"
    public let url: URL

    public init(directory: URL) {
        url = directory.appendingPathComponent(Self.fileName, isDirectory: false)
    }

    /// `Application Support/io.kodera.app/matrix-access-ended.json`; `nil` when the directory cannot be made.
    public static func applicationSupport() -> FileMatrixAccessEndedStore? {
        guard let base = try? FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                                      appropriateFor: nil, create: true) else { return nil }
        return FileMatrixAccessEndedStore(directory: base.appendingPathComponent("io.kodera.app", isDirectory: true))
    }

    /// The probe `load` writes to learn whether the directory takes a write. One fixed name, so a probe left
    /// behind by a process that stopped between its write and its removal is overwritten and removed next time.
    public var probeURL: URL {
        url.deletingLastPathComponent().appendingPathComponent(".\(Self.fileName).probe", isDirectory: false)
    }

    /// The kept keys, read only from a directory that still takes a write: a record that could not be written
    /// there would read as missing (or as an older list) on relaunch, so an unwritable directory throws as an
    /// unreadable record does, whether or not the file exists. A missing file is empty; any other read error,
    /// or bytes that are not a list of keys, throws.
    public func load() throws -> Set<String> {
        let keys: Set<String>
        do {
            keys = Set(try JSONDecoder().decode([String].self, from: Data(contentsOf: url)))
        } catch where Self.isMissingFile(error) {
            keys = []
        }
        try confirmWritableDirectory()
        return keys
    }

    /// Makes the directory if needed, then writes and removes the probe file in it. Throws when either fails.
    private func confirmWritableDirectory() throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data().write(to: probeURL)
        try FileManager.default.removeItem(at: probeURL)
    }

    public func save(_ keys: Set<String>) throws {
        let manager = FileManager.default
        // A probe left behind by a process that stopped mid-check.
        try? manager.removeItem(at: probeURL)
        guard !keys.isEmpty else {
            do { try manager.removeItem(at: url) } catch where Self.isMissingFile(error) {}
            return
        }
        try manager.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        let data = try JSONEncoder().encode(keys.sorted())
        try data.write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        var excluded = url
        try excluded.setResourceValues(values)
    }

    private static func isMissingFile(_ error: any Error) -> Bool {
        if let cocoa = error as? CocoaError, [.fileNoSuchFile, .fileReadNoSuchFile].contains(cocoa.code) { return true }
        let underlying = (error as NSError).userInfo[NSUnderlyingErrorKey] as? NSError
        return [error as NSError, underlying].contains {
            $0?.domain == NSPOSIXErrorDomain && $0?.code == Int(ENOENT)
        }
    }
}

/// `MatrixAccessEndedStore` in `UserDefaults`: account keys only, never a token. It backs the file record up,
/// so a pending removal whose file write failed (Application Support read-only) still survives the process.
public struct UserDefaultsMatrixAccessEndedStore: MatrixAccessEndedStore, @unchecked Sendable {
    public static let defaultsKey = "io.kodera.app.matrixAccessEndedKeys"
    public struct Unreadable: Error {}
    private let defaults: UserDefaults

    public init(defaults: UserDefaults) {
        self.defaults = defaults
    }

    /// Empty when nothing was ever kept; a value that is not a list of keys throws.
    public func load() throws -> Set<String> {
        guard let value = defaults.object(forKey: Self.defaultsKey) else { return [] }
        guard let keys = value as? [String] else { throw Unreadable() }
        return Set(keys)
    }

    public func save(_ keys: Set<String>) throws {
        if keys.isEmpty {
            defaults.removeObject(forKey: Self.defaultsKey)
        } else {
            defaults.set(keys.sorted(), forKey: Self.defaultsKey)
        }
    }
}

/// The file record, backed up in a second store. A read needs the primary (its failure still fails closed)
/// and takes every key either one lists; a write always reaches the backup and reports the primary's failure,
/// so the record in memory stays unconfirmed while the backup keeps the keys across a relaunch.
public struct CompositeMatrixAccessEndedStore: MatrixAccessEndedStore {
    public let primary: any MatrixAccessEndedStore
    public let backup: any MatrixAccessEndedStore

    public init(primary: any MatrixAccessEndedStore, backup: any MatrixAccessEndedStore) {
        self.primary = primary
        self.backup = backup
    }

    public func load() throws -> Set<String> {
        try primary.load().union(backup.load())
    }

    public func save(_ keys: Set<String>) throws {
        let backedUp = Swift.Result<Void, any Error> { try backup.save(keys) }
        try primary.save(keys)
        try backedUp.get()
    }
}

/// The record when no directory can hold it: every read and write throws, so `MatrixAccessEndedAccounts`
/// admits nothing rather than run on a record that a relaunch would lose.
public struct FailingMatrixAccessEndedStore: MatrixAccessEndedStore {
    public struct Unavailable: Error {}

    public init() {}

    public func load() throws -> Set<String> { throw Unavailable() }
    public func save(_ keys: Set<String>) throws { throw Unavailable() }
}

/// One admission of a homeserver account: the account's generation when it was admitted, whether the
/// member's own tap made it, and whether the account was ended then. A session issued under it is kept only
/// while the account is still at that generation, i.e. no `403` was recorded meanwhile.
public struct MatrixAccountAdmission: Equatable, Sendable {
    public let generation: UInt64
    public let memberTapped: Bool
    /// The account's stored session was removed (`.ended`, or a pending removal that just succeeded): no
    /// session held in memory from before is used under this admission.
    public let wasEnded: Bool
    /// The account's count of finished device logouts when it was admitted: a session issued under it is
    /// never stored onto a device whose logout finished after that (`canStoreOnDevice`), since that logout may
    /// already have revoked it.
    public let deviceLogoutSeq: UInt64

    public init(generation: UInt64, memberTapped: Bool, wasEnded: Bool = false, deviceLogoutSeq: UInt64 = 0) {
        self.generation = generation
        self.memberTapped = memberTapped
        self.wasEnded = wasEnded
        self.deviceLogoutSeq = deviceLogoutSeq
    }
}

/// The homeserver accounts whose access ended (exchange `403`, SRV-ADR-0027), keyed by `accountKey`. Shared by
/// every transport of a session model, so a reopened channel knows too. Nothing here touches another
/// homeserver or the Core realm grant. A pending removal is also kept in `store`, read back at init: a relaunch
/// retries the removal before the stored session can be used. While that record cannot be read, or its last
/// write failed, nothing is admitted at all (fail closed) until a retry succeeds.
public final class MatrixAccessEndedAccounts: @unchecked Sendable {
    public enum State: Equatable, Sendable {
        /// The stored session could not be removed yet: it is never restored, and its removal is retried first.
        case removalPending
        /// The stored session is gone. No automatic work (poll, workspace start, reopened channel) goes back to
        /// that homeserver; only the member's own tap tries again, and the state stays until that try succeeds.
        case ended
    }

    private let lock = NSLock()
    private var states: [String: State] = [:]
    /// Per account, bumped by every recorded `403` and every recovery; never reset, so an old admission can
    /// never match again.
    private var generations: [String: UInt64] = [:]
    /// Per account, the Matrix device ID of the session whose recovery last committed. A session that lost to
    /// that recovery is spared its logout only when it was issued for that same device.
    private var recoveredDeviceIds: [String: String] = [:]
    /// Per account and vault slot (one row per organisation binding), the Matrix device and access token of
    /// the session last stored there (under the vault lock, `sessionStored`). A session issued for one of
    /// those devices with another token lost to it: a logout of the losing session would end that slot's
    /// stored session too, whichever organisation's slot it is.
    private var establishedSlots: [String: [String: (deviceId: String, accessToken: String)]] = [:]
    /// Per account, the access tokens of rows their writers did not keep: stored while the persisted record
    /// was unconfirmed (`sessionStored`, under the vault lock), or refused by their writer once the lock was
    /// released (`confirmStoredSession`). No reader restores such a row (`isUnkeptStoredSession`). Each token
    /// leaves only when its own writer confirms it; a sibling's row, a `403`, a recovery or the row's removal
    /// never clears another token's mark, so a reader holding a stale copy still refuses it. Only a vault wipe
    /// drops the account's marks.
    private var unkeptTokens: [String: Set<String>] = [:]
    /// Per account with a pending removal, the vault slots whose unkept row is owed a removal (a Keychain
    /// failure, or a removal a repaired record refused). Only those rows go when it is retried: a sibling
    /// organisation's row on the same account stays, and so does the record of its slot.
    private var pendingSlotRemovals: [String: Set<String>] = [:]
    /// The accounts whose pending removal takes every row of the account (a `403`, a legacy record, or an
    /// unkept row whose slot is not known). Such a removal never narrows to slots.
    private var pendingAccountRemovals: Set<String> = []
    /// Per account and Matrix device, the logouts of a losing session in flight (`beginDeviceLogout`): no
    /// session is stored onto that device until they are over, so none is kept that the logout ends.
    private var activeDeviceLogouts: [String: [String: Int]] = [:]
    /// Per account, the logouts in flight whose device is unknown (a malformed answer's token): no session is
    /// stored onto any device of that account until they are over.
    private var activeAccountLogouts: [String: Int] = [:]
    /// Per account, the count of finished device logouts; never reset, not even by a vault wipe, so an
    /// admission from before a logout never compares as after it (`MatrixAccountAdmission.deviceLogoutSeq`).
    private var deviceLogoutSeq: [String: UInt64] = [:]
    /// Per account and Matrix device, the `deviceLogoutSeq` at which that device's last logout finished.
    private var lastLoggedOutDeviceSeq: [String: [String: UInt64]] = [:]
    /// Per account, the `deviceLogoutSeq` at which the last logout of an unknown device finished.
    private var lastLoggedOutAnyDeviceSeq: [String: UInt64] = [:]
    /// Per account, the sign-in sheets admitted to present (`beginPresentation`): every one is cancelled as
    /// soon as the account moves past the admission it was begun under, or the record becomes unconfirmed.
    private var presentations: [String: [UUID: MatrixSsoPresentationLease]] = [:]
    /// Under `lock`: the presentations to cancel once it is released (`locked`).
    private var cancelsDue: [MatrixSsoPresentationLease] = []
    private let store: (any MatrixAccessEndedStore)?
    /// `store` could not be read: which removals are pending is unknown.
    private var loadFailed = false
    /// The last write to `store` failed: a relaunch could forget a pending removal.
    private var saveUnconfirmed = false

    /// Runs `body` under `lock`, then cancels the presentations it made due, outside the lock: a cancellation
    /// hook never runs while this record is held.
    private func locked<T>(_ body: () -> T) -> T {
        let (value, due): (T, [MatrixSsoPresentationLease]) = lock.withLock {
            let value = body()
            defer { cancelsDue = [] }
            return (value, cancelsDue)
        }
        for lease in due { lease.cancel() }
        return value
    }

    /// Under `lock`: the persisted record is unconfirmed. No admission holds any more, so every sheet goes.
    private func markUnconfirmed() {
        saveUnconfirmed = true
        for key in presentations.keys { dueCancel(key) }
    }

    /// Under `lock`.
    private func dueCancel(_ key: String) {
        guard let leases = presentations.removeValue(forKey: key) else { return }
        cancelsDue.append(contentsOf: leases.values)
    }

    public init(store: (any MatrixAccessEndedStore)? = nil) {
        self.store = store
        guard let store else { return }
        do {
            for raw in try store.load() { applyPersisted(raw) }
        } catch {
            loadFailed = true
        }
    }

    /// The account key: issuer, server name and user ID, encoded so that no part can run into another.
    public static func accountKey(issuer: String, serverName: String, userId: String) -> String {
        let parts = [issuer, serverName, userId]
        guard let data = try? JSONEncoder().encode(parts), let key = String(data: data, encoding: .utf8) else {
            return parts.joined(separator: "\n")
        }
        return key
    }

    /// A kept key as `accountKey` writes it today. Earlier builds joined the three parts with newlines; such a
    /// key is read as those parts, so its account is still held back and a sign-out still finds its issuer.
    static func normalizeKey(_ raw: String) -> String {
        if issuer(of: raw) != nil { return raw }
        let parts = raw.split(separator: "\n", omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 3 else { return raw }
        return accountKey(issuer: parts[0], serverName: parts[1], userId: parts[2])
    }

    /// The issuer of an account key, or of a slot's kept entry (its account key's three parts and the slot).
    private static func issuer(of key: String) -> String? {
        guard let parts = try? JSONDecoder().decode([String].self, from: Data(key.utf8)),
              parts.count == 3 || parts.count == 4 else {
            return nil
        }
        return parts[0]
    }

    /// The issuer a kept entry belongs to, whether it is an account's or one slot's.
    static func issuerOfEntry(_ raw: String) -> String? { issuer(of: parseEntry(raw).key) }

    /// A kept entry owed by one vault slot: the account key's three parts and the slot, as one JSON array. An
    /// account key that is not three JSON parts (an older or opaque key) is kept with its slot as two parts.
    static func slotEntry(_ key: String, slot: String) -> String {
        var parts = (try? JSONDecoder().decode([String].self, from: Data(key.utf8))).flatMap { $0.count == 3 ? $0 : nil }
            ?? [key]
        parts.append(slot)
        guard let data = try? JSONEncoder().encode(parts), let entry = String(data: data, encoding: .utf8) else {
            // Never a whole-account removal narrowed by accident: an entry that cannot be written is the account.
            return key
        }
        return entry
    }

    /// A kept entry read back: its account key, and the slot it owes when it is a slot's entry (`nil`: the
    /// whole account's, a `403`'s or one written before slots were kept).
    static func parseEntry(_ raw: String) -> (key: String, slot: String?) {
        if let parts = try? JSONDecoder().decode([String].self, from: Data(raw.utf8)) {
            if parts.count == 4 {
                return (accountKey(issuer: parts[0], serverName: parts[1], userId: parts[2]), parts[3])
            }
            if parts.count == 2 { return (parts[0], parts[1]) }
        }
        return (normalizeKey(raw), nil)
    }

    /// Under `lock`, at init: a kept entry marks its account pending, for its slot or for the whole account.
    private func applyPersisted(_ raw: String) {
        let (key, slot) = Self.parseEntry(raw)
        states[key] = .removalPending
        if let slot {
            pendingSlotRemovals[key, default: []].insert(slot)
        } else {
            pendingAccountRemovals.insert(key)
        }
    }

    /// Under `lock`: whether `key`'s pending removal takes the whole account (also when no slot is known).
    private func isAccountWidePending(_ key: String) -> Bool {
        pendingAccountRemovals.contains(key) || (pendingSlotRemovals[key]?.isEmpty ?? true)
    }

    /// Under `lock`: `key` owes no removal any more (it ended, recovered or was wiped).
    private func clearPending(_ key: String) {
        pendingAccountRemovals.remove(key)
        pendingSlotRemovals.removeValue(forKey: key)
    }

    /// Under `lock`: `key`'s pending removal takes the whole account; any slot it owed goes with it.
    private func markAccountPending(_ key: String) {
        states[key] = .removalPending
        pendingAccountRemovals.insert(key)
        pendingSlotRemovals.removeValue(forKey: key)
    }

    public func state(_ key: String) -> State? { locked { states[key] } }

    public func generation(_ key: String) -> UInt64 { locked { generations[key, default: 0] } }

    /// Whether the record in memory matches `store` (always, without one).
    public var isPersisted: Bool { locked { !loadFailed && !saveUnconfirmed } }

    /// Whether nothing is known against `key`: no `403` recorded, and the persisted record was read and its
    /// last write confirmed.
    public func isClear(_ key: String) -> Bool { locked { !loadFailed && !saveUnconfirmed && states[key] == nil } }

    /// Whether the removal of `key`'s stored session that started at `generation` may still go ahead: its
    /// removal is pending and nothing (a newer `403`, a recovery, a sign-out) happened to the account since.
    /// The vault asks this under its own lock, right before it removes anything.
    public func isPendingRemoval(_ key: String, generation: UInt64) -> Bool {
        locked { states[key] == .removalPending && generations[key, default: 0] == generation }
    }

    /// Records a `403` for `key`: `removed` says whether its stored session is gone.
    public func record(_ key: String, removed: Bool) {
        locked {
            // A `403` ends every session of the account, whichever slot: no slot's record and no recovery is
            // relied on any more (as `endRecordingGeneration`).
            recoveredDeviceIds.removeValue(forKey: key)
            establishedSlots.removeValue(forKey: key)
            if removed {
                states[key] = .ended
                clearPending(key)
            } else {
                markAccountPending(key)
            }
            bump(key)
            persistPending()
        }
    }

    /// A `403` for `key`: the account is held back (pending, and persisted) before its stored session is
    /// removed, so a session stored concurrently either is removed too or sees the account ended. `remove` is
    /// given the generation of this removal; it removes nothing unless `isPendingRemoval` still holds for it.
    /// The account becomes `.ended` only while that generation is still pending: a removal that finishes after
    /// a newer `403` (or a recovery) leaves the newer state, and its persisted record, as they are. Returns
    /// whether this removal succeeded and was recorded.
    /// `shouldEnd` is asked under the lock before anything is recorded: `false` (the caller's session was
    /// retired meanwhile) records nothing and removes nothing.
    @discardableResult
    public func end(_ key: String, shouldEnd: () -> Bool = { true },
                    remove: (_ generation: UInt64) -> Bool) -> Bool {
        endRecordingGeneration(key, shouldEnd: shouldEnd, remove: remove).removed
    }

    /// `end`, also returning the exact generation this `403` was recorded at, assigned under the lock (`nil`
    /// when `shouldEnd` refused and nothing was recorded). A later cleanup scoped to this `403` uses it as
    /// is: read again after the lock is released, the generation may already be a sibling's recovery.
    @discardableResult
    public func endRecordingGeneration(_ key: String, shouldEnd: () -> Bool = { true },
                                       remove: (_ generation: UInt64) -> Bool) -> (removed: Bool, generation: UInt64?) {
        let started: UInt64? = locked {
            guard shouldEnd() else { return nil }
            // A `403` ends every session of the account: its removal takes every row, whichever slot.
            markAccountPending(key)
            recoveredDeviceIds.removeValue(forKey: key)
            establishedSlots.removeValue(forKey: key)
            bump(key)
            persistPending()
            return generations[key, default: 0]
        }
        guard let generation = started else { return (false, nil) }
        let removed = remove(generation)
        let ended: Bool = locked {
            guard removed, generations[key, default: 0] == generation, states[key] == .removalPending else {
                if saveUnconfirmed { persistPending() }
                return false
            }
            states[key] = .ended
            clearPending(key)
            persistPending()
            return true
        }
        return (ended, generation)
    }

    /// Under `lock`. Every admission begun before goes, and its sheets are cancelled. Unkept rows stay marked:
    /// a reader that read one before this step still refuses it.
    private func bump(_ key: String) {
        generations[key, default: 0] &+= 1
        dueCancel(key)
    }

    /// Under `lock`: reads `store` again after a failed read, keeping every key it lists as pending unless
    /// this run already knows more. `false` while it still cannot be read.
    private func reloadIfNeeded() -> Bool {
        guard loadFailed, let store else { return true }
        guard let keys = try? store.load() else { return false }
        loadFailed = false
        let known = Set(states.keys)
        var reloaded: Set<String> = []
        for raw in keys {
            let key = Self.parseEntry(raw).key
            guard !known.contains(key) else { continue }
            applyPersisted(raw)
            reloaded.insert(key)
        }
        for key in reloaded { bump(key) }
        markUnconfirmed()
        return true
    }

    /// Under `lock`: the pending removals, and only those, go to `store`. Never written over a record that
    /// could not be read. `false` when the write is not confirmed; it is retried before the next admission.
    @discardableResult
    private func persistPending() -> Bool {
        guard let store else { return true }
        guard reloadIfNeeded() else {
            markUnconfirmed()
            return false
        }
        do {
            var entries: Set<String> = []
            for (key, state) in states where state == .removalPending {
                if isAccountWidePending(key) {
                    entries.insert(key)
                } else {
                    for slot in pendingSlotRemovals[key] ?? [] { entries.insert(Self.slotEntry(key, slot: slot)) }
                }
            }
            try store.save(entries)
            saveUnconfirmed = false
            return true
        } catch {
            markUnconfirmed()
            return false
        }
    }

    /// Whether `key` may be restored, synced or exchanged now; `nil` holds it back. Nothing is admitted while
    /// the persisted record cannot be read or written. A pending removal is retried first (`remove`, outside
    /// the lock, given the generation it retries) and nothing is admitted until it succeeds and the account is
    /// still at that generation; an ended account is admitted only for the member's own tap, and stays ended:
    /// a tapped try that fails leaves every later untapped one held back.
    /// `remove` is given the slot it must remove, or `nil` for every row of the account (a `403`). A removal
    /// owed by slots removes those rows only, one by one: each slot that went is no longer owed (and its record
    /// goes), every sibling slot's row and record stay, and the account ends once no slot is owed any more.
    public func admission(_ key: String, memberTapped: Bool,
                          remove: (_ generation: UInt64, _ slot: String?) -> Bool) -> MatrixAccountAdmission? {
        enum First { case held, admitted(MatrixAccountAdmission), retry(UInt64, owed: [String]?) }
        // The state and its generation are read together: a `403` in between is never admitted under a
        // generation that already includes it.
        let first: First = locked {
            guard reloadIfNeeded(), !saveUnconfirmed || persistPending() else { return .held }
            let generation = generations[key, default: 0]
            let seq = deviceLogoutSeq[key, default: 0]
            switch states[key] {
            case .removalPending:
                return .retry(generation, owed: isAccountWidePending(key) ? nil : pendingSlotRemovals[key].map { $0.sorted() })
            case .ended:
                guard memberTapped else { return .held }
                return .admitted(MatrixAccountAdmission(generation: generation, memberTapped: true, wasEnded: true,
                                                        deviceLogoutSeq: seq))
            case nil:
                return .admitted(MatrixAccountAdmission(generation: generation, memberTapped: memberTapped,
                                                        deviceLogoutSeq: seq))
            }
        }
        switch first {
        case .held:
            return nil
        case let .admitted(admission):
            return admission
        case let .retry(generation, owed):
            if let owed {
                enum Step { case stale, more, ended(MatrixAccountAdmission?) }
                for slot in owed {
                    // A row the Keychain kept stays owed; the next slot is still tried.
                    guard remove(generation, slot) else { continue }
                    // The slot's removal and, when it was the last one owed, the account's end are one step under
                    // the lock: a slot-scoped pending removal is never left with no slot owed, where a
                    // concurrent retry would read it as the whole account's and remove every sibling's row.
                    let step: Step = locked {
                        // A newer `403`, a recovery, a newly owed slot or a sign-out happened meanwhile: this
                        // retry's result is stale and changes nothing.
                        guard generations[key, default: 0] == generation, states[key] == .removalPending,
                              !pendingAccountRemovals.contains(key) else { return .stale }
                        pendingSlotRemovals[key]?.remove(slot)
                        if pendingSlotRemovals[key]?.isEmpty == true { pendingSlotRemovals.removeValue(forKey: key) }
                        establishedSlots[key]?.removeValue(forKey: slot)
                        if establishedSlots[key]?.isEmpty == true { establishedSlots.removeValue(forKey: key) }
                        guard pendingSlotRemovals[key]?.isEmpty ?? true else {
                            // Other slots are still owed: only those stay kept.
                            persistPending()
                            return .more
                        }
                        states[key] = .ended
                        clearPending(key)
                        // Only the owed slots' rows went: every sibling slot's record stays (its row is still in
                        // the vault, so its device is still never logged out over it).
                        guard persistPending(), memberTapped else { return .ended(nil) }
                        return .ended(MatrixAccountAdmission(generation: generation, memberTapped: true, wasEnded: true,
                                                             deviceLogoutSeq: deviceLogoutSeq[key, default: 0]))
                    }
                    switch step {
                    case .stale: return nil
                    case .more: continue
                    case let .ended(admission): return admission
                    }
                }
                // Some owed row is still in the vault (or another writer moved the account on): held back.
                return nil
            }
            guard remove(generation, nil) else { return nil }
            return locked {
                // A newer `403`, a recovery or a sign-out happened while the removal ran: this retry's result
                // is stale and changes nothing.
                guard generations[key, default: 0] == generation, states[key] == .removalPending else { return nil }
                states[key] = .ended
                clearPending(key)
                // The pending removal took every row of the account: no slot's record is relied on any more.
                establishedSlots.removeValue(forKey: key)
                guard persistPending(), memberTapped else { return nil }
                return MatrixAccountAdmission(generation: generation, memberTapped: true, wasEnded: true,
                                              deviceLogoutSeq: deviceLogoutSeq[key, default: 0])
            }
        }
    }

    /// `admission` with a removal that does not tell slots apart: it is given only the generation, and each owed
    /// slot's retry calls it once.
    public func admission(_ key: String, memberTapped: Bool,
                          remove: (_ generation: UInt64) -> Bool) -> MatrixAccountAdmission? {
        admission(key, memberTapped: memberTapped) { generation, _ in remove(generation) }
    }

    public func admits(_ key: String, memberTapped: Bool, remove: (_ generation: UInt64) -> Bool) -> Bool {
        admission(key, memberTapped: memberTapped, remove: remove) != nil
    }

    public func admits(_ key: String, memberTapped: Bool,
                       remove: (_ generation: UInt64, _ slot: String?) -> Bool) -> Bool {
        admission(key, memberTapped: memberTapped, remove: remove) != nil
    }

    /// Whether `admission` still holds: no `403` was recorded for `key` (and it did not recover) since.
    /// Never while the persisted record cannot be read or its last write is unconfirmed: a relaunch could
    /// have lost a `403` recorded meanwhile.
    public func isCurrent(_ key: String, _ admission: MatrixAccountAdmission) -> Bool {
        locked { !loadFailed && !saveUnconfirmed && generations[key, default: 0] == admission.generation }
    }

    /// Whether `key` is ended at `generation`: a `403` whose removal succeeded, with no recovery, newer `403`
    /// or sign-out since. The vault asks this under its own lock before removing a row stored meanwhile.
    public func isEnded(_ key: String, generation: UInt64) -> Bool {
        locked { states[key] == .ended && generations[key, default: 0] == generation }
    }

    /// `key`'s ended state, if it is ended: the generation to remove a row under (`isEnded`). `nil` when it is
    /// clear (it recovered, or was never ended) or its removal is still pending (that removal takes the row).
    public func endedGeneration(_ key: String) -> UInt64? {
        locked { states[key] == .ended ? generations[key, default: 0] : nil }
    }

    /// Whether a row stored under `admission` and then found unkept may be removed at `generation`, the
    /// generation `unkeptWriteGeneration` gave: the account is ended there (with no recovery, newer `403` or
    /// sign-out since), or it is still clear at that admission's own generation while the persisted record is
    /// unconfirmed (another account's marker write failed after the write). Never a pending removal (that
    /// removal takes the row) and never a sibling's recovery at a newer generation. The vault asks this under
    /// its own lock, right before it removes anything. With `accessToken`, a clear account's row is removed
    /// only while the row last stored in `slot` is still that token's: a sibling's row stored since stays.
    /// A clear account that moved past the writer's admission (`admissionGeneration`, a losing tapped
    /// recovery whose winner stored in another organisation's slot) also gives up a row that is still marked
    /// unkept and is still the one last stored in `slot`: only that slot's row goes, and the account is left
    /// as it is. At the admission's own generation a repaired record still refuses here (the removal then
    /// becomes pending). The same holds when a sibling's recovery committed after the removal was claimed
    /// (the account clear past `generation`): the row still marked unkept and last stored in `slot` goes.
    public func canRemoveUnkeptWrite(_ key: String, generation: UInt64, accessToken: String? = nil,
                                     slot: String = "", admissionGeneration: UInt64? = nil) -> Bool {
        locked {
            let current = generations[key, default: 0]
            if current > generation, states[key] == nil, let accessToken {
                // A sibling's recovery committed between this claim and the vault lock: the row still marked
                // unkept and still last stored in `slot` is this write's own, and only it goes.
                return isOwnUnkeptSlot(key, slot: slot, accessToken: accessToken)
            }
            guard current == generation else { return false }
            switch states[key] {
            case .ended: return true
            case nil:
                if loadFailed || saveUnconfirmed {
                    return accessToken.map { isLatestStored(key, slot: slot, accessToken: $0) } ?? true
                }
                guard let accessToken, let admissionGeneration, generation > admissionGeneration else { return false }
                return isOwnUnkeptSlot(key, slot: slot, accessToken: accessToken)
            case .removalPending: return false
            }
        }
    }

    /// Under `lock`: `accessToken` is still marked unkept and is the token last recorded in `slot` under the
    /// vault lock (never a slot this record knows nothing of).
    private func isOwnUnkeptSlot(_ key: String, slot: String, accessToken: String) -> Bool {
        unkeptTokens[key]?.contains(accessToken) == true && establishedSlots[key]?[slot]?.accessToken == accessToken
    }

    /// A row stored in `slot` with `accessToken` and found unkept was removed: the record of it as that slot's
    /// stored session goes (nothing on its device is stored there any more); every other slot's record stays.
    /// Its unkept mark stays: a reader that read the row before its removal still refuses it.
    public func unkeptWriteRemoved(_ key: String, accessToken: String, slot: String = "") {
        locked {
            guard establishedSlots[key]?[slot]?.accessToken == accessToken else { return }
            establishedSlots[key]?.removeValue(forKey: slot)
            if establishedSlots[key]?.isEmpty == true { establishedSlots.removeValue(forKey: key) }
        }
    }

    /// The generation at which a row stored under `admission` that will not be kept may be removed
    /// (`canRemoveUnkeptWrite`), or `nil` when it must stay where it is.
    public func unkeptWriteGeneration(_ key: String, admission: MatrixAccountAdmission?) -> UInt64? {
        locked {
            let generation = generations[key, default: 0]
            switch states[key] {
            case .ended:
                return generation
            case nil:
                guard loadFailed || saveUnconfirmed, let admission, admission.generation == generation else { return nil }
                return generation
            case .removalPending:
                return nil
            }
        }
    }

    /// Whether a session issued under `admission` for `deviceId` lost to a sibling's session on that same
    /// device: either the account moved past that admission and is clear again, and the recovery that
    /// committed was for `deviceId`; or a session stored for it since, in any organisation's slot and at any
    /// generation, is on `deviceId` with another access token than `accessToken` (`nil`: the account moved
    /// past that admission). The sibling's session is the account's now; a logout of the losing session would
    /// end that device too. A losing session on another device, or the stored session itself (same token), is
    /// not superseded: it is logged out, or Synapse would keep it. The persisted record's state is not asked:
    /// another account's failed marker write says nothing about this account's sessions.
    public func wasSupersededByRecovery(_ key: String, admission: MatrixAccountAdmission, deviceId: String,
                                        accessToken: String? = nil) -> Bool {
        locked { superseded(key, admission: admission, deviceId: deviceId, accessToken: accessToken) }
    }

    /// Under `lock`: whether no other row than `accessToken`'s was stored in `slot` since (none recorded
    /// there: a vault that records nothing under its lock).
    private func isLatestStored(_ key: String, slot: String, accessToken: String) -> Bool {
        establishedSlots[key]?[slot].map { $0.accessToken == accessToken } ?? true
    }

    /// Under `lock`: `wasSupersededByRecovery`, also for a losing session whose device is unknown (`nil`, a
    /// malformed answer whose token is readable but whose device is not). That one is conservatively taken as
    /// superseded once a recovery committed past its admission, or once any slot holds a stored session with
    /// another token: its device may be that session's.
    /// Every state asks the slots still recorded. A whole account's removal (a `403`, or a retry that took
    /// every row) leaves none, so an ended account then holds nothing back. A pending removal, or an ended
    /// account whose owed slots alone were removed, still does while a sibling's slot is recorded: that row is
    /// still in the vault, and a logout of its device would end it.
    private func superseded(_ key: String, admission: MatrixAccountAdmission, deviceId: String?,
                            accessToken: String?) -> Bool {
        let generation = generations[key, default: 0]
        let movedOn = generation > admission.generation
        let recovered = states[key] == nil && movedOn ? recoveredDeviceIds[key] : nil
        let slots = establishedSlots[key].map { Array($0.values) } ?? []
        guard let deviceId else {
            if recovered != nil { return true }
            return slots.contains { slot in accessToken.map { slot.accessToken != $0 } ?? true }
        }
        if recovered == deviceId { return true }
        return slots.contains { slot in
            slot.deviceId == deviceId && (accessToken.map { slot.accessToken != $0 } ?? movedOn)
        }
    }

    /// A session for `key` was stored in `slot` (its organisation binding's vault row): called under the vault
    /// lock, right after the write (and after any recovery it committed), so `wasSupersededByRecovery` knows
    /// which device and token each slot holds.
    /// Stored while the persisted record is unconfirmed, the row is marked unkept in the same step, before the
    /// vault lock is released: no reader restores it (`isUnkeptStoredSession`) until its writer confirms it
    /// (`confirmStoredSession`). A row stored with the record confirmed clears only its own token's mark: an
    /// earlier unkept token stays marked.
    public func sessionStored(_ key: String, slot: String = "", deviceId: String, accessToken: String) {
        locked { storeUnlocked(key, slot: slot, deviceId: deviceId, accessToken: accessToken, forceUnkept: false) }
    }

    /// Under `lock`: `sessionStored`; `forceUnkept` marks the row unkept whatever the persisted record's state.
    private func storeUnlocked(_ key: String, slot: String, deviceId: String, accessToken: String, forceUnkept: Bool) {
        establishedSlots[key, default: [:]][slot] = (deviceId, accessToken)
        if forceUnkept || loadFailed || saveUnconfirmed {
            unkeptTokens[key, default: []].insert(accessToken)
        } else {
            unmarkUnkept(key, accessToken: accessToken)
        }
    }

    /// Under `lock`: `accessToken`'s unkept mark goes, and only that one.
    private func unmarkUnkept(_ key: String, accessToken: String) {
        guard var tokens = unkeptTokens[key] else { return }
        tokens.remove(accessToken)
        unkeptTokens[key] = tokens.isEmpty ? nil : tokens
    }

    /// Whether the row read for `key`, with `accessToken`, is one its writer has not kept (or refused): it is
    /// never restored, cached or sent. The mark outlives a sibling's later write, so a copy read before that
    /// write is still refused. A token that was never marked is not refused for differing from the row last
    /// stored: another organisation's row for the same account, or one this run did not write, is kept.
    public func isUnkeptStoredSession(_ key: String, accessToken: String) -> Bool {
        locked { unkeptTokens[key]?.contains(accessToken) == true }
    }

    /// The writer of the row stored with `accessToken` will not keep it (its tapped recovery lost): the row is
    /// marked unkept, so no reader restores it before its cleanup, and a stale copy is refused after it.
    public func markUnkeptStoredSession(_ key: String, accessToken: String) {
        locked { _ = unkeptTokens[key, default: []].insert(accessToken) }
    }

    /// The writer of the row stored with `accessToken` under `admission` checks, once the vault lock is
    /// released, whether it keeps it: only while `admission` still holds (`isCurrent`). Its unkept mark
    /// then goes in the same step, so a reader restores that row from now on. `false`: the row is not kept,
    /// and is marked unkept in the same step (a marker write that failed after the row was stored), so no
    /// reader restores it before its cleanup.
    public func confirmStoredSession(_ key: String, admission: MatrixAccountAdmission, accessToken: String) -> Bool {
        locked {
            guard !loadFailed, !saveUnconfirmed, generations[key, default: 0] == admission.generation else {
                unkeptTokens[key, default: []].insert(accessToken)
                return false
            }
            unmarkUnkept(key, accessToken: accessToken)
            return true
        }
    }

    /// Reserves the logout of a losing session (issued under `admission` for `deviceId`, with `accessToken`)
    /// as one step under the lock: `nil` when no logout may run, because a sibling's session on that device
    /// owns the account (`wasSupersededByRecovery`) or another logout of that device is already in flight
    /// (it ends this session too). Otherwise no session is stored onto `deviceId` (`hasActiveDeviceLogout`)
    /// until the lease is finished, once the logout is over. Asked under the vault lock, so a sibling's store
    /// on that device either came first (and is seen here) or waits for the lease.
    /// A `nil` device (a malformed answer whose token is readable but whose device is not) is asked the same
    /// question first: once a recovery committed past its admission, or any slot holds a stored session with
    /// another token, no logout runs (its device may be that session's). Otherwise it reserves every device of
    /// the account: none is stored onto while that logout is in flight.
    /// Once the lease is finished, a session issued under an admission from before it is never stored onto
    /// that device (`canStoreOnDevice`): the logout may have revoked it.
    public func beginDeviceLogout(_ key: String, deviceId: String?, admission: MatrixAccountAdmission?,
                                  accessToken: String) -> MatrixDeviceLogoutLease? {
        locked {
            if let admission, superseded(key, admission: admission, deviceId: deviceId, accessToken: accessToken) {
                return nil
            }
            guard let deviceId else {
                activeAccountLogouts[key, default: 0] += 1
                return MatrixDeviceLogoutLease { [weak self] in self?.finishDeviceLogout(key, deviceId: nil) }
            }
            guard activeDeviceLogouts[key]?[deviceId, default: 0] ?? 0 == 0 else { return nil }
            activeDeviceLogouts[key, default: [:]][deviceId, default: 0] += 1
            return MatrixDeviceLogoutLease { [weak self] in self?.finishDeviceLogout(key, deviceId: deviceId) }
        }
    }

    private func finishDeviceLogout(_ key: String, deviceId: String?) {
        locked {
            if let deviceId {
                guard let count = activeDeviceLogouts[key]?[deviceId] else { return }
                if count > 1 {
                    activeDeviceLogouts[key]?[deviceId] = count - 1
                } else {
                    activeDeviceLogouts[key]?.removeValue(forKey: deviceId)
                    if activeDeviceLogouts[key]?.isEmpty == true { activeDeviceLogouts.removeValue(forKey: key) }
                }
            } else {
                guard let count = activeAccountLogouts[key] else { return }
                activeAccountLogouts[key] = count > 1 ? count - 1 : nil
            }
            deviceLogoutSeq[key, default: 0] &+= 1
            let seq = deviceLogoutSeq[key, default: 0]
            if let deviceId {
                lastLoggedOutDeviceSeq[key, default: [:]][deviceId] = seq
            } else {
                lastLoggedOutAnyDeviceSeq[key] = seq
            }
        }
    }

    /// Under `lock`: `hasActiveDeviceLogout`.
    private func hasActiveDeviceLogoutUnlocked(_ key: String, deviceId: String) -> Bool {
        (activeDeviceLogouts[key]?[deviceId] ?? 0) > 0 || (activeAccountLogouts[key] ?? 0) > 0
    }

    /// Whether a logout of `deviceId` (or of an unknown device) for `key` is in flight: a session is not
    /// stored onto that device now. The vault asks this under its own lock, right before it writes.
    public func hasActiveDeviceLogout(_ key: String, deviceId: String) -> Bool {
        locked { hasActiveDeviceLogoutUnlocked(key, deviceId: deviceId) }
    }

    /// Whether a session issued under `admission` may be stored onto `deviceId` now: no logout of that device
    /// is in flight, and none finished since `admission` was taken (that logout may have revoked the session
    /// before it was delivered). An admission taken after the logout finished stores again. The vault asks
    /// this under its own lock, right before it writes.
    public func canStoreOnDevice(_ key: String, deviceId: String, admission: MatrixAccountAdmission?) -> Bool {
        locked {
            guard !hasActiveDeviceLogoutUnlocked(key, deviceId: deviceId) else { return false }
            guard let admission else { return true }
            return (lastLoggedOutDeviceSeq[key]?[deviceId] ?? 0) <= admission.deviceLogoutSeq
                && (lastLoggedOutAnyDeviceSeq[key] ?? 0) <= admission.deviceLogoutSeq
        }
    }

    /// Admits a sign-in sheet under `admission` as one step under the lock: `false` once the account moved
    /// past it (a `403`, a recovery) or the persisted record is unconfirmed. Otherwise `lease` stays
    /// registered until it ends, and is cancelled the moment the account moves past that admission.
    public func beginPresentation(_ key: String, admission: MatrixAccountAdmission,
                                  lease: MatrixSsoPresentationLease) -> Bool {
        let registered: UUID? = locked {
            guard !loadFailed, !saveUnconfirmed, generations[key, default: 0] == admission.generation else { return nil }
            let id = UUID()
            presentations[key, default: [:]][id] = lease
            return id
        }
        guard let registered else { return false }
        // Outside this record's lock: the lease's own lock is never taken while this one is held.
        lease.onEnd { [weak self] in self?.endPresentation(key, id: registered) }
        return true
    }

    private func endPresentation(_ key: String, id: UUID) {
        locked {
            presentations[key]?.removeValue(forKey: id)
            if presentations[key]?.isEmpty == true { presentations.removeValue(forKey: key) }
        }
    }

    /// A row stored under `generation` and then found unkept could not be removed (the Keychain refused): while
    /// the account is still at that generation and `shouldRecord` holds under the lock, its removal becomes
    /// pending, persisted, so no later start restores the row before a retried removal succeeds. The persisted
    /// record's state is not asked again: a sibling may have repaired it after the write was found unkept, and
    /// the row is still unkept. Returns whether it was recorded.
    /// With `accessToken` (the unkept row's own), a clear account records nothing once another row was stored
    /// in `slot` since (a sibling's replacement): that row stays, and no logout of its device is reserved over
    /// it. A sibling's row in another organisation's slot does not stop it: the unkept row is still in its own
    /// slot, and only its removal is pending. That sibling's slot stays recorded, so a logout of its device is
    /// still never reserved over it.
    /// Only `slot` is owed (persisted as that slot's entry), also when another slot's removal is already
    /// pending; without a token or a slot the whole account's removal is, even when only slots were owed
    /// until then. A clear account that moved past `generation` (a sibling's recovery committed after the
    /// claim), or an ended one (a sibling's owed slot was retried and ended it after the claim), still records
    /// it while the row is still marked unkept and last stored in `slot`.
    @discardableResult
    public func recordUnkeptRemovalFailed(_ key: String, generation: UInt64, accessToken: String? = nil,
                                          slot: String = "", shouldRecord: () -> Bool) -> Bool {
        locked {
            guard shouldRecord() else { return false }
            let current = generations[key, default: 0]
            switch states[key] {
            case .removalPending:
                // The whole account's removal takes the row anyway.
                if isAccountWidePending(key) { return false }
                // Another slot's removal is already owed: this slot's row is owed too, unless a sibling stored
                // over it.
                if let accessToken, !slot.isEmpty {
                    guard isLatestStored(key, slot: slot, accessToken: accessToken) else { return false }
                    if pendingSlotRemovals[key]?.contains(slot) == true { return true }
                    markRemovalPendingForUnkeptRow(key, slot: slot, accessToken: accessToken)
                    return true
                }
                // Which row is unkept is not known: removing only the owed slots would leave it restorable, so
                // the removal becomes the whole account's.
                markRemovalPendingForUnkeptRow(key, slot: slot, accessToken: accessToken)
                return true
            case nil where current > generation:
                // A sibling's recovery committed after this removal was claimed: the row is still this write's
                // own while it is still marked unkept and last stored in `slot`, and its removal is owed.
                guard let accessToken, isOwnUnkeptSlot(key, slot: slot, accessToken: accessToken) else { return false }
            case nil:
                guard current == generation else { return false }
                if let accessToken, !isLatestStored(key, slot: slot, accessToken: accessToken) { return false }
            case .ended where current > generation:
                // Another writer's owed slot was retried and ended the account after this removal was claimed:
                // this row is still owed while it is still marked unkept and last stored in `slot`.
                guard let accessToken, isOwnUnkeptSlot(key, slot: slot, accessToken: accessToken) else { return false }
            case .ended:
                guard current == generation else { return false }
            }
            markRemovalPendingForUnkeptRow(key, slot: slot, accessToken: accessToken)
            return true
        }
    }

    /// Under `lock`: an unkept row in `slot` is owed a removal. The account is held back (pending, persisted);
    /// the record of that slot's row goes, while every other slot's stays (its row is still in the vault).
    private func markRemovalPendingForUnkeptRow(_ key: String, slot: String, accessToken: String?) {
        let wasPending = states[key] == .removalPending
        recoveredDeviceIds.removeValue(forKey: key)
        if let accessToken, !slot.isEmpty, !(wasPending && isAccountWidePending(key)) {
            // Only this slot is owed (with any slot already owed): its retry removes that row alone.
            states[key] = .removalPending
            pendingSlotRemovals[key, default: []].insert(slot)
            if establishedSlots[key]?[slot]?.accessToken == accessToken { establishedSlots[key]?.removeValue(forKey: slot) }
            if establishedSlots[key]?.isEmpty == true { establishedSlots.removeValue(forKey: key) }
        } else {
            // Which row is unkept is not known: the whole account's removal is owed, and no slot's record is
            // relied on.
            markAccountPending(key)
            establishedSlots.removeValue(forKey: key)
        }
        bump(key)
        persistPending()
    }

    /// Claims the removal of a row stored under `admission` and then found unkept, as one step under the
    /// lock: the generation to remove it at (`canRemoveUnkeptWrite`), or `nil` when this caller removes
    /// nothing. An ended account, or one still clear at that admission's generation with the persisted record
    /// unconfirmed, gives its generation. A whole account's pending removal already owns the row; one owed by
    /// other slots does not, so this slot is owed too (`nil` then). When the record was repaired
    /// (by a sibling) after the write was found unkept, the account is still clear at that generation but the
    /// row is still unkept: while `shouldRecord` holds, its removal becomes pending, persisted, so no start
    /// restores it and the next admission removes it first; `nil` then too.
    /// On a clear account, all of this holds only while the row last stored in `slot` is still `accessToken`'s
    /// (the writer's own): a sibling's row stored since in that slot is never marked, removed or forgotten.
    /// A clear account that moved past the admission (a sibling's tapped recovery won, in another
    /// organisation's slot) gives its generation for this slot's row alone, while that row is still marked
    /// unkept and is still the one last stored there: the row is never restorable, the account stays clear,
    /// and the sibling's slot is untouched.
    public func claimUnkeptWriteRemoval(_ key: String, admission: MatrixAccountAdmission?, accessToken: String,
                                        slot: String = "", shouldRecord: () -> Bool) -> UInt64? {
        locked {
            let generation = generations[key, default: 0]
            switch states[key] {
            case .ended:
                return generation
            case .removalPending:
                // The whole account's removal takes the row. Slots' removals take only theirs: this slot's row
                // is owed too, while it is still this write's (no sibling stored over it). A row whose slot is
                // not known makes the removal the whole account's: the owed slots alone would leave it.
                if !isAccountWidePending(key) {
                    if !slot.isEmpty {
                        if pendingSlotRemovals[key]?.contains(slot) != true,
                           isLatestStored(key, slot: slot, accessToken: accessToken), shouldRecord() {
                            markRemovalPendingForUnkeptRow(key, slot: slot, accessToken: accessToken)
                        }
                    } else if shouldRecord() {
                        markRemovalPendingForUnkeptRow(key, slot: "", accessToken: nil)
                    }
                }
                return nil
            case nil:
                guard let admission else { return nil }
                if generation > admission.generation {
                    return isOwnUnkeptSlot(key, slot: slot, accessToken: accessToken) ? generation : nil
                }
                guard admission.generation == generation,
                      isLatestStored(key, slot: slot, accessToken: accessToken) else { return nil }
                if loadFailed || saveUnconfirmed { return generation }
                guard shouldRecord() else { return nil }
                markRemovalPendingForUnkeptRow(key, slot: slot, accessToken: accessToken)
                return nil
            }
        }
    }

    /// A tapped try for `key` stored a new session: the account is no longer ended, unless a `403` was
    /// recorded after that try was admitted. A pending removal is kept, and nothing recovers while the
    /// persisted record cannot be read or its last write is unconfirmed (a relaunch could lose a `403`
    /// recorded meanwhile). Returns the admission the new session now holds under (the recovery moves the
    /// account to a new generation), or `nil` when it did not recover.
    /// `deviceId` is the Matrix device of the stored session (`wasSupersededByRecovery`).
    @discardableResult
    public func recovered(_ key: String, admission: MatrixAccountAdmission, deviceId: String) -> MatrixAccountAdmission? {
        locked { recoverUnlocked(key, admission: admission, deviceId: deviceId) }
    }

    /// Under `lock`: `recovered`.
    private func recoverUnlocked(_ key: String, admission: MatrixAccountAdmission,
                                 deviceId: String) -> MatrixAccountAdmission? {
        guard !loadFailed, !saveUnconfirmed, admission.memberTapped,
              generations[key, default: 0] == admission.generation, states[key] == .ended else { return nil }
        states[key] = nil
        clearPending(key)
        recoveredDeviceIds[key] = deviceId
        bump(key)
        return MatrixAccountAdmission(generation: generations[key, default: 0], memberTapped: true,
                                      deviceLogoutSeq: deviceLogoutSeq[key, default: 0])
    }

    /// A session for `key` was stored in `slot`, under the vault lock right after the write, with the recovery
    /// it asks for (`recovering`, a tapped try's admission; `nil`: none) as one step under this record's lock:
    /// the recovery is tried, the slot's device and token are recorded, and the row is marked unkept when the
    /// persisted record is unconfirmed, or when its admission was an ended account's and the recovery did not
    /// commit (it lost, or the record was unconfirmed then). No repair of the record by another account can
    /// fall between the failed recovery and the mark: a reader never restores that row before its writer
    /// decides. Returns the admission the row holds under once recovered (`nil`: it did not recover).
    @discardableResult
    public func recoverAndStoreSession(_ key: String, slot: String = "", deviceId: String, accessToken: String,
                                       recovering admission: MatrixAccountAdmission?) -> MatrixAccountAdmission? {
        locked {
            let recovered = admission.flatMap { recoverUnlocked(key, admission: $0, deviceId: deviceId) }
            let lostRecovery = admission?.wasEnded == true && recovered == nil
            storeUnlocked(key, slot: slot, deviceId: deviceId, accessToken: accessToken, forceUnkept: lostRecovery)
            return recovered
        }
    }

    /// The vault of `issuer` was wiped (sign-out; `nil`: the whole vault, as `retireAndWipe(issuer: nil)`):
    /// its accounts have no stored session left to hold back, and a later sign-in starts afresh. Every other
    /// issuer's accounts are kept as they are. Returns whether the record was written: `false` leaves the
    /// wiped issuer's keys in `store`, and the caller retries the wipe on the next launch.
    @discardableResult
    public func vaultWiped(issuer: String?) -> Bool {
        locked {
            // Read first: the issuer's keys in a record that could not be read are dropped too. While it still
            // cannot be read, nothing is dropped: the caller keeps the wipe to retry.
            guard reloadIfNeeded() else {
                markUnconfirmed()
                return false
            }
            for key in states.keys where issuer == nil || Self.issuer(of: key) == issuer {
                states[key] = nil
                clearPending(key)
                bump(key)
            }
            for key in recoveredDeviceIds.keys where issuer == nil || Self.issuer(of: key) == issuer {
                recoveredDeviceIds.removeValue(forKey: key)
            }
            for key in establishedSlots.keys where issuer == nil || Self.issuer(of: key) == issuer {
                establishedSlots.removeValue(forKey: key)
            }
            for key in unkeptTokens.keys where issuer == nil || Self.issuer(of: key) == issuer {
                unkeptTokens.removeValue(forKey: key)
            }
            return persistPending()
        }
    }
}

/// Matrix device session credentials sealed inside `KeychainSessionVault` (`KDV1`).
public struct PersistedMatrixSession: Equatable, Sendable {
    public let homeserverOrigin: String
    public let serverName: String
    public let userId: String
    public let deviceId: String
    public let accessToken: String
    public let refreshToken: String?

    public init(
        homeserverOrigin: String,
        serverName: String,
        userId: String,
        deviceId: String,
        accessToken: String,
        refreshToken: String?
    ) throws(MatrixClientFailure) {
        guard !homeserverOrigin.isEmpty,
              (try? MatrixServerName(serverName)) != nil,
              (try? MatrixUserId(userId)) != nil,
              Kdv1SessionVaultCodec.isValidVaultDeviceId(deviceId),
              !accessToken.isEmpty,
              accessToken.utf8.count <= 4096,
              accessToken.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else {
            throw .invalidInput
        }
        if let refreshToken {
            guard !refreshToken.isEmpty,
                  refreshToken.utf8.count <= 4096,
                  refreshToken.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else {
                throw .invalidInput
            }
        }
        self.homeserverOrigin = homeserverOrigin
        self.serverName = serverName
        self.userId = userId
        self.deviceId = deviceId
        self.accessToken = accessToken
        self.refreshToken = refreshToken
    }

    public func encodeVaultData() throws(MatrixClientFailure) -> Data {
        var obj: [String: Any] = [
            "version": 1,
            "homeserver_origin": homeserverOrigin,
            "server_name": serverName,
            "user_id": userId,
            "device_id": deviceId,
            "access_token": accessToken,
        ]
        if let refreshToken {
            obj["refresh_token"] = refreshToken
        }
        guard let data = try? JSONSerialization.data(withJSONObject: obj, options: [.sortedKeys]) else {
            throw .invalidInput
        }
        return data
    }

    public static func decodeVaultData(_ data: Data) throws(MatrixClientFailure) -> PersistedMatrixSession {
        guard let parsed = try? StrictJSON.parse(data, byteLimit: StrictJSON.byteLimit),
              let root = parsed.object,
              root["version"]?.integer == 1,
              let homeserverOrigin = root["homeserver_origin"]?.string,
              let serverName = root["server_name"]?.string,
              let userId = root["user_id"]?.string,
              let deviceId = root["device_id"]?.string,
              let accessToken = root["access_token"]?.string else {
            throw .protocolViolation
        }
        let refreshToken: String?
        if let rawRefresh = root["refresh_token"], !rawRefresh.isNull {
            guard let str = rawRefresh.string else { throw .protocolViolation }
            refreshToken = str
        } else {
            refreshToken = nil
        }
        return try PersistedMatrixSession(
            homeserverOrigin: homeserverOrigin,
            serverName: serverName,
            userId: userId,
            deviceId: deviceId,
            accessToken: accessToken,
            refreshToken: refreshToken
        )
    }
}

public struct MatrixSyncBatch: Equatable, Sendable {
    public let nextBatch: String
    public var plaintextAllowedRooms: Set<String> = []
    /// Membership loss or a security boundary that no longer permits this transport.
    public var authorityLostRooms: Set<String> = []
    /// Rooms where Matrix sync observed encryption or confidential/security markers (`m.room.encryption`,
    /// `m.room.encrypted`, `io.kodera.room.confidential`, `io.kodera.room.security`).
    public var encryptedRooms: Set<String> = []
    /// Encryption algorithm advertised by `m.room.encryption` (`content.algorithm`) per room ID, when present.
    public var roomEncryptionAlgorithms: [String: String] = [:]
    public let roomEvents: [String: [MatrixRawTimelineEvent]]
    public let roomDeltas: [String: MatrixRoomSyncDelta]

    public init(nextBatch: String, roomEvents: [String: [MatrixRawTimelineEvent]]) {
        self.nextBatch = nextBatch
        self.roomEvents = roomEvents
        self.roomDeltas = roomEvents.mapValues { MatrixRoomSyncDelta(events: $0) }
    }

    public init(nextBatch: String, roomDeltas: [String: MatrixRoomSyncDelta]) {
        self.nextBatch = nextBatch
        self.roomDeltas = roomDeltas
        self.roomEvents = roomDeltas.mapValues(\.events)
    }
}

public struct MatrixTimelinePage: Sendable {
    public let events: [MatrixRawTimelineEvent]
    public let endToken: String?
    public init(events: [MatrixRawTimelineEvent], endToken: String?) {
        self.events = events; self.endToken = endToken
    }
}

public struct AttachmentUploadPayload: Equatable, Sendable {
    public let filename: String
    public let contentType: AttachmentMimeType
    public let data: Data

    public init(filename: String, contentType: AttachmentMimeType, data: Data) throws {
        guard !data.isEmpty, data.count <= AttachmentMetadataRef.maxSizeBytes else {
            throw MatrixClientFailure.payloadTooLarge
        }
        let cleaned = AttachmentMetadataRef.cleanFilename(filename)
        guard !cleaned.isEmpty, cleaned.count <= AttachmentMetadataRef.maxFilenameLength else {
            throw MatrixClientFailure.invalidInput
        }
        self.filename = cleaned
        self.contentType = contentType
        self.data = data
    }
}

/// Server-advertised Matrix homeserver capabilities (`GET /_matrix/client/v3/capabilities`).
public struct MatrixCapabilities: Equatable, Sendable {
    public let canChangePassword: Bool
    public let defaultRoomVersion: String?
    public let availableRoomVersions: [String: String]

    public static let failClosed = MatrixCapabilities(
        canChangePassword: false,
        defaultRoomVersion: nil,
        availableRoomVersions: [:]
    )

    public init(
        canChangePassword: Bool = false,
        defaultRoomVersion: String? = nil,
        availableRoomVersions: [String: String] = [:]
    ) {
        self.canChangePassword = canChangePassword
        self.defaultRoomVersion = defaultRoomVersion
        self.availableRoomVersions = availableRoomVersions
    }
}

/// Core-resolved attachment metadata and short-lived credential-free download URL.
public struct AttachmentDownloadResolution: Equatable, Sendable {
    public let id: String
    public let filename: String
    public let contentType: AttachmentMimeType
    public let sizeBytes: Int
    public let sha256: String
    public let downloadURL: URL
    public let expiresAt: String
    public let disposition: String

    public init(
        id: String,
        filename: String,
        contentType: AttachmentMimeType,
        sizeBytes: Int,
        sha256: String,
        downloadURL: URL,
        expiresAt: String,
        disposition: String = "attachment"
    ) {
        self.id = id
        self.filename = filename
        self.contentType = contentType
        self.sizeBytes = sizeBytes
        self.sha256 = sha256
        self.downloadURL = downloadURL
        self.expiresAt = expiresAt
        self.disposition = disposition
    }
}

/// Matrix user directory entry or joined-room roster member.
public struct MatrixDirectoryUser: Equatable, Hashable, Identifiable, Sendable {
    public let userId: String
    public let displayName: String?
    public let avatarUrl: String?

    public var id: String { userId }

    public init(userId: String, displayName: String? = nil, avatarUrl: String? = nil) {
        self.userId = userId
        self.displayName = displayName
        self.avatarUrl = avatarUrl
    }
}

/// Bounded per-room summary returned by direct-message overview sync.
public struct MatrixDirectRoomSnapshot: Equatable, Sendable {
    public let roomId: String
    public let memberDisplayNames: [String: String]
    public let memberAvatarUrls: [String: String]
    public let unreadCount: Int
    public let lastMessageBody: String?
    public let lastMessageSender: String?
    public let lastMessageTimestampMs: Int64?
    public let isConfidential: Bool
    public let encryptionAlgorithm: String?

    public init(
        roomId: String,
        memberDisplayNames: [String: String] = [:],
        memberAvatarUrls: [String: String] = [:],
        unreadCount: Int = 0,
        lastMessageBody: String? = nil,
        lastMessageSender: String? = nil,
        lastMessageTimestampMs: Int64? = nil,
        isConfidential: Bool = false,
        encryptionAlgorithm: String? = nil
    ) {
        self.roomId = roomId
        self.memberDisplayNames = memberDisplayNames
        self.memberAvatarUrls = memberAvatarUrls
        self.unreadCount = max(0, unreadCount)
        self.lastMessageBody = isConfidential ? nil : lastMessageBody
        self.lastMessageSender = isConfidential ? nil : lastMessageSender
        self.lastMessageTimestampMs = lastMessageTimestampMs
        self.isConfidential = isConfidential
        self.encryptionAlgorithm = encryptionAlgorithm
    }
}

/// Output of a scalable direct-message overview sync pass.
public struct MatrixDirectSyncResult: Equatable, Sendable {
    public let nextBatch: String
    public let directMap: [String: [String]]?
    public let joinedRooms: [String: MatrixDirectRoomSnapshot]
    public let pendingInvites: [PendingDirectInvite]
    public let leftRoomIds: Set<String>

    public init(
        nextBatch: String,
        directMap: [String: [String]]? = nil,
        joinedRooms: [String: MatrixDirectRoomSnapshot] = [:],
        pendingInvites: [PendingDirectInvite] = [],
        leftRoomIds: Set<String> = []
    ) {
        self.nextBatch = nextBatch
        self.directMap = directMap
        self.joinedRooms = joinedRooms
        self.pendingInvites = pendingInvites
        self.leftRoomIds = leftRoomIds
    }
}

/// High-level conversation transport consumed by `ChannelConversationView` without exposing raw URLs in `App/`.
public protocol ChannelConversationTransport: Sendable {
    var ownUserId: String { get }
    func updateChannelSecurity(organisationId: String, channelId: String, isConfidential: Bool?) async
    func bootstrapRoom(organisationId: String, channelId: String) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch)
    /// `allowsInteractiveFallback: true` only for the load the member's own tap started ("Open messages", Try
    /// again, refresh): that one call, and nothing after it, may let the sign-in sheet stand in for an
    /// unavailable exchange. The permission is never kept on the transport.
    func bootstrapRoom(organisationId: String, channelId: String,
                       allowsInteractiveFallback: Bool) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch)
    func bootstrapDirectRoom(roomId: String,
                             allowsInteractiveFallback: Bool) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch)
    func syncRoom(roomId: String, since: String?) async throws(MatrixClientFailure) -> MatrixSyncBatch
    /// `allowsSignInPrompt: false` is for background polling: when the session cannot be renewed silently it
    /// fails with `.unauthorized` instead of opening the sign-in sheet.
    func syncRoom(roomId: String, since: String?, allowsSignInPrompt: Bool) async throws(MatrixClientFailure) -> MatrixSyncBatch
    /// As `bootstrapRoom(organisationId:channelId:allowsInteractiveFallback:)`, for one update.
    func syncRoom(roomId: String, since: String?, allowsSignInPrompt: Bool,
                  allowsInteractiveFallback: Bool) async throws(MatrixClientFailure) -> MatrixSyncBatch
    func sendMessage(
        roomId: String,
        transactionId: String,
        body: String,
        replyToEventId: String?,
        attachments: [AttachmentMetadataRef]
    ) async throws(MatrixClientFailure) -> String
    func editMessage(
        roomId: String,
        transactionId: String,
        targetEventId: String,
        newBody: String
    ) async throws(MatrixClientFailure) -> String
    func redactEvent(
        roomId: String,
        transactionId: String,
        targetEventId: String
    ) async throws(MatrixClientFailure) -> String
    func sendReaction(
        roomId: String,
        transactionId: String,
        targetEventId: String,
        emojiKey: String
    ) async throws(MatrixClientFailure) -> String
    func uploadAttachment(
        organisationId: String,
        channelId: String,
        payload: AttachmentUploadPayload
    ) async throws(MatrixClientFailure) -> AttachmentMetadataRef
    func uploadAttachment(
        organisationId: String,
        channelId: String,
        payload: AttachmentUploadPayload,
        onTicketCreated: (@Sendable (String) -> Void)?
    ) async throws(MatrixClientFailure) -> AttachmentMetadataRef
    func uploadRoomAttachment(
        organisationId: String,
        roomId: String,
        payload: AttachmentUploadPayload,
        onTicketCreated: (@Sendable (String) -> Void)?
    ) async throws(MatrixClientFailure) -> AttachmentMetadataRef
    func resolveAttachmentDownload(
        organisationId: String,
        attachmentId: String
    ) async throws(MatrixClientFailure) -> AttachmentDownloadResolution
    func downloadAttachmentBytes(
        resolution: AttachmentDownloadResolution,
        expectedSha256: String?,
        expectedSizeBytes: Int?
    ) async throws(MatrixClientFailure) -> Data
    func cancelAttachmentUpload(
        organisationId: String,
        attachmentId: String
    ) async throws(MatrixClientFailure)
    func inviteToRoom(
        roomId: String,
        userId: String
    ) async throws(MatrixClientFailure)
    func fetchCapabilities() async throws(MatrixClientFailure) -> MatrixCapabilities
    func backfillRoomPage(roomId: String, fromToken: String, toToken: String?, limit: Int) async throws(MatrixClientFailure) -> MatrixTimelinePage
    func backfillRoomMessages(
        roomId: String,
        fromToken: String,
        limit: Int
    ) async throws(MatrixClientFailure) -> [MatrixRawTimelineEvent]
    /// The backfill of a background poll passes `allowsSignInPrompt: false`, like its `syncRoom`.
    func backfillRoomMessages(
        roomId: String,
        fromToken: String,
        limit: Int,
        allowsSignInPrompt: Bool
    ) async throws(MatrixClientFailure) -> [MatrixRawTimelineEvent]
}

public extension ChannelConversationTransport {
    func updateChannelSecurity(organisationId: String, channelId: String, isConfidential: Bool?) async {}

    /// Transports without the exchange have no fallback to permit.
    func bootstrapRoom(organisationId: String, channelId: String,
                       allowsInteractiveFallback: Bool) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch) {
        try await bootstrapRoom(organisationId: organisationId, channelId: channelId)
    }

    func bootstrapDirectRoom(roomId: String,
                             allowsInteractiveFallback: Bool) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch) {
        let batch = try await syncRoom(roomId: roomId, since: nil, allowsSignInPrompt: true,
                                       allowsInteractiveFallback: allowsInteractiveFallback)
        return (roomId, batch)
    }

    func uploadAttachment(
        organisationId: String,
        channelId: String,
        payload: AttachmentUploadPayload,
        onTicketCreated: (@Sendable (String) -> Void)?
    ) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        try await uploadAttachment(organisationId: organisationId, channelId: channelId, payload: payload)
    }

    func uploadRoomAttachment(
        organisationId: String,
        roomId: String,
        payload: AttachmentUploadPayload,
        onTicketCreated: (@Sendable (String) -> Void)?
    ) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        throw .plaintextForbidden
    }

    func resolveAttachmentDownload(
        organisationId: String,
        attachmentId: String
    ) async throws(MatrixClientFailure) -> AttachmentDownloadResolution {
        throw .serviceUnavailable
    }

    func downloadAttachmentBytes(
        resolution: AttachmentDownloadResolution,
        expectedSha256: String?,
        expectedSizeBytes: Int?
    ) async throws(MatrixClientFailure) -> Data {
        throw .serviceUnavailable
    }

    func cancelAttachmentUpload(
        organisationId: String,
        attachmentId: String
    ) async throws(MatrixClientFailure) {
        throw .serviceUnavailable
    }

    func inviteToRoom(roomId: String, userId: String) async throws(MatrixClientFailure) {
        throw .serviceUnavailable
    }

    func fetchCapabilities() async throws(MatrixClientFailure) -> MatrixCapabilities {
        .failClosed
    }

    func syncRoom(roomId: String, since: String?, allowsSignInPrompt: Bool) async throws(MatrixClientFailure) -> MatrixSyncBatch {
        try await syncRoom(roomId: roomId, since: since)
    }

    func syncRoom(roomId: String, since: String?, allowsSignInPrompt: Bool,
                  allowsInteractiveFallback: Bool) async throws(MatrixClientFailure) -> MatrixSyncBatch {
        try await syncRoom(roomId: roomId, since: since, allowsSignInPrompt: allowsSignInPrompt)
    }

    func backfillRoomPage(roomId: String, fromToken: String, toToken: String?, limit: Int) async throws(MatrixClientFailure) -> MatrixTimelinePage {
        MatrixTimelinePage(events: try await self.backfillRoomMessages(roomId: roomId, fromToken: fromToken, limit: limit), endToken: nil)
    }

    func backfillRoomMessages(
        roomId: String,
        fromToken: String,
        limit: Int
    ) async throws(MatrixClientFailure) -> [MatrixRawTimelineEvent] {
        []
    }

    func backfillRoomMessages(
        roomId: String,
        fromToken: String,
        limit: Int,
        allowsSignInPrompt: Bool
    ) async throws(MatrixClientFailure) -> [MatrixRawTimelineEvent] {
        try await backfillRoomMessages(roomId: roomId, fromToken: fromToken, limit: limit)
    }
}

/// Workspace-scoped authoritative registry of Matrix room IDs bound to Core channels.
/// Shared across channel transports and the shared DM transport so `bindDirectRoomSecurity`
/// refuses any room belonging to a Core channel even across separate `MatrixRoomClient` instances.
public final class CoreChannelRoomRegistry: @unchecked Sendable {
    private let lock = NSLock()
    private var boundKeys: Set<String> = []
    private var boundRoomIds: Set<String> = []

    public init() {}

    public func register(origin: String, roomId: String) {
        lock.withLock {
            boundKeys.insert(origin + "/" + roomId)
            boundRoomIds.insert(roomId)
        }
    }

    public func contains(origin: String, roomId: String) -> Bool {
        lock.withLock {
            boundKeys.contains(origin + "/" + roomId) || boundRoomIds.contains(roomId)
        }
    }

    public func clear() {
        lock.withLock {
            boundKeys.removeAll()
            boundRoomIds.removeAll()
        }
    }
}

/// Matrix Client-Server v3 room transport + Core-scoped 3-step attachment uploader.
/// Enforces origin validation, zero redirects, ephemeral credential-free sessions, and bounded JSON responses.
public actor MatrixRoomClient {
    public static let syncTimelineLimit = 25
    public static let syncResponseByteLimit = 262_144

    public static func boundedSyncFilterJSON(roomId: String) throws(MatrixClientFailure) -> String {
        let filter: [String: Any] = ["room": [
            "rooms": [roomId],
            "state": ["types": ["m.room.encryption", "io.kodera.room.security", "io.kodera.room.confidential"], "limit": 16],
            "timeline": ["limit": syncTimelineLimit], "ephemeral": ["types": []], "account_data": ["types": []],
        ], "presence": ["types": []], "account_data": ["types": []]]
        return try serializeSyncFilter(filter)
    }

    static func serializeSyncFilter(_ filter: [String: Any]) throws(MatrixClientFailure) -> String {
        guard JSONSerialization.isValidJSONObject(filter) else { throw .invalidInput }
        do {
            return String(decoding: try JSONSerialization.data(withJSONObject: filter, options: [.sortedKeys]), as: UTF8.self)
        } catch {
            throw .invalidInput
        }
    }

    // Actors are reentrant across HTTP waits; serialize the complete room-knowledge transaction.
    private var syncing = false
    private var syncWaiters: [CheckedContinuation<Void, Never>] = []
    private func acquireSync() async {
        if !self.syncing { self.syncing = true; return }
        await withCheckedContinuation { self.syncWaiters.append($0) }
    }
    /// Tests only: how many operations wait for the sync slot.
    var syncWaiterCount: Int { syncWaiters.count }
    private func releaseSync() {
        if self.syncWaiters.isEmpty { self.syncing = false }
        else { self.syncWaiters.removeFirst().resume() }
    }

    // Actors are reentrant across HTTP waits; serialize the complete `m.direct` GET -> transform -> PUT RMW.
    private var directAccountDataBusy = false
    private var directAccountDataWaiters: [CheckedContinuation<Void, Never>] = []
    private func acquireDirectAccountData() async {
        if !self.directAccountDataBusy { self.directAccountDataBusy = true; return }
        await withCheckedContinuation { self.directAccountDataWaiters.append($0) }
    }
    private func releaseDirectAccountData() {
        if self.directAccountDataWaiters.isEmpty { self.directAccountDataBusy = false }
        else { self.directAccountDataWaiters.removeFirst().resume() }
    }

    private struct RoomSecurity {
        var corePublic: Bool
        var matrixKnown = false
        var blocked = false
    }
    private var security: [String: RoomSecurity] = [:]
    private var channelRooms: [String: String] = [:]

    private func securityKey(_ origin: String, _ roomId: String) -> String { origin + "/" + roomId }

    func bindChannelSecurity(organisationId: String, channelId: String, origin: String, roomId: String, isConfidential: Bool?) {
        let key = securityKey(origin, roomId)
        let previous = security[key]
        security[key] = RoomSecurity(corePublic: isConfidential == false, matrixKnown: previous?.matrixKnown == true, blocked: previous?.blocked == true || isConfidential == true)
        channelRooms[organisationId + ":" + channelId] = key
        coreChannelRoomRegistry.register(origin: origin, roomId: roomId)
    }

    /// Binds a direct-message room as ordinary until Matrix `/sync` confirms or observes encryption.
    /// Refuses rooms already bound to a Core channel (locally or in the shared workspace registry)
    /// and preserves existing `corePublic` and sticky `blocked`.
    public func bindDirectRoomSecurity(origin: String, roomId: String) throws(MatrixClientFailure) {
        let key = securityKey(origin, roomId)
        guard !channelRooms.values.contains(key),
              !coreChannelRoomRegistry.contains(origin: origin, roomId: roomId) else {
            throw .invalidInput
        }
        let previous = security[key]
        security[key] = RoomSecurity(
            corePublic: previous?.corePublic ?? true,
            matrixKnown: previous?.matrixKnown == true,
            blocked: previous?.blocked == true
        )
    }

    func updateChannelSecurity(organisationId: String, channelId: String, isConfidential: Bool?) {
        guard let key = channelRooms[organisationId + ":" + channelId] else { return }
        security[key]?.corePublic = isConfidential == false
        if isConfidential == true { security[key]?.blocked = true }
    }

    public func requirePlaintextAllowed(origin: String, roomId: String) throws(MatrixClientFailure) {
        try fence.checkActive()
        guard let state = security[securityKey(origin, roomId)], state.corePublic, state.matrixKnown, !state.blocked else {
            throw .plaintextForbidden
        }
    }

    func isRoomEncryptionBlocked(origin: String, roomId: String) -> Bool {
        security[securityKey(origin, roomId)]?.blocked == true
    }

    private func requireUploadAllowed(organisationId: String, channelId: String) throws(MatrixClientFailure) {
        try fence.checkActive()
        guard let key = channelRooms[organisationId + ":" + channelId], let state = security[key],
              state.corePublic, state.matrixKnown, !state.blocked else { throw .plaintextForbidden }
    }

    func channelConfidentiality(organisationId: String, channelId: String) async throws(MatrixClientFailure) -> Bool? {
        try Self.channelConfidentiality(await CoreWorkspaceClient(requester: coreRequester).fetch(organisationId: organisationId), channelId: channelId)
    }

    nonisolated static func channelConfidentiality(_ outcome: WorkspaceOutcome, channelId: String) throws(MatrixClientFailure) -> Bool? {
        switch outcome {
        case let .loaded(snapshot):
            let channels = snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels)
            guard let channel = channels.first(where: { $0.id == channelId && $0.lifecycle == .active }) else { throw .forbidden }
            return channel.isConfidential
        case .signedOut: throw .signedOut
        case .signedOutNotWiped: throw .signedOutNotWiped
        case let .unavailable(failure):
            switch failure {
            case .forbidden: throw .forbidden
            case .notFound: throw .notFound
            case .protocolViolation: throw .protocolViolation
            case .serviceUnavailable: throw .serviceUnavailable
            case .identityUnavailable: throw .identityUnavailable
            case let .transport(reason): throw .transport(reason)
            }
        }
    }

    public func joinRoom(homeserverOrigin: String, matrixAccessToken: String, roomId: String) async throws(MatrixClientFailure) {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        guard (try? MatrixRoomId(roomId)) != nil,
              let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/rooms/\(Self.percentEncodePathSegment(roomId))/join") else { throw .invalidInput }
        let root = try await matrixJSONRequest(url: url, method: "POST", matrixAccessToken: matrixAccessToken, jsonBody: Data("{}".utf8))
        guard root["room_id"]?.string == roomId else { throw .protocolViolation }
    }

    private static let forbiddenPresignedHeaders: Set<String> = [
        "authorization", "cookie", "set-cookie", "host", "origin", "referer",
        "content-length", "transfer-encoding", "connection",
    ]

    nonisolated func makeRoomAccessClient() -> RoomAccessClient {
        RoomAccessClient(loopback: loopback, timeout: timeout, protocolClass: protocolClass, fence: fence)
    }

    private let coreRequester: CoreRequester
    private let loopback: LoopbackPolicy
    private let fence: SessionFence
    private let coreChannelRoomRegistry: CoreChannelRoomRegistry
    private let protocolClass: URLProtocol.Type?
    private let timeout: TimeInterval

    public init(
        coreRequester: CoreRequester,
        loopback: LoopbackPolicy,
        fence: SessionFence = SessionFence(),
        coreChannelRoomRegistry: CoreChannelRoomRegistry = CoreChannelRoomRegistry(),
        protocolClass: URLProtocol.Type? = nil,
        timeout: TimeInterval = 15
    ) {
        self.coreRequester = coreRequester
        self.loopback = loopback
        self.fence = fence
        self.coreChannelRoomRegistry = coreChannelRoomRegistry
        self.protocolClass = protocolClass
        self.timeout = timeout
    }

    /// Derives the deployment Matrix base domain from a validated `coreApiOrigin` (`api.kodera.io` -> `kodera.io`).
    public static func deriveMatrixDomain(fromCoreApiOrigin coreApiOrigin: String, loopback: LoopbackPolicy) -> String? {
        guard let url = URL(string: coreApiOrigin),
              let rawHost = url.host?.lowercased(),
              !rawHost.isEmpty else {
            return nil
        }
        if rawHost == "localhost" || rawHost == "127.0.0.1" || rawHost == "::1" {
            return loopback == .admitForDevelopment ? "kodera.test" : nil
        }
        for prefix in ["api.", "core."] where rawHost.hasPrefix(prefix) {
            let candidate = String(rawHost.dropFirst(prefix.count))
            if candidate.contains("."), TrustPolicy.validDNSName(candidate) {
                return candidate
            }
        }
        return rawHost.contains(".") && TrustPolicy.validDNSName(rawHost) ? rawHost : nil
    }

    /// Discovers the Matrix homeserver origin via `/.well-known/matrix/client` on `{organisationSlug}.{matrixDomain}`,
    /// falling back to `{scheme}://{organisationSlug}.{matrixDomain}` on HTTP `404`.
    public func discoverHomeserverOrigin(
        organisationSlug: String,
        matrixDomain: String
    ) async throws(MatrixClientFailure) -> String {
        guard Self.isValidDNSLabel(organisationSlug), TrustPolicy.validDNSName(matrixDomain.lowercased()) else {
            throw .invalidInput
        }
        let host = "\(organisationSlug.lowercased()).\(matrixDomain.lowercased())"
        let defaultOrigin = "https://\(host)"
        do {
            try IssuerAdmission.validateOrigin(defaultOrigin, loopback: loopback)
        } catch {
            throw .invalidInput
        }
        guard let wellKnownURL = URL(string: defaultOrigin + "/.well-known/matrix/client") else {
            throw .invalidInput
        }

        try fence.checkActive()
        let response = await MatrixHTTPTransport(
            protocolClass: protocolClass,
            timeout: timeout,
            maxResponseBytes: StrictJSON.byteLimit,
            fence: fence
        ).perform(
            url: wellKnownURL,
            method: "GET",
            bearerToken: nil,
            headers: ["Accept": "application/json", "Cache-Control": "no-store"],
            body: nil
        )
        try fence.checkActive()

        switch response {
        case .redirected, .tooLarge:
            throw .protocolViolation
        case let .failure(reason):
            throw .transport(reason)
        case let .response(status, body):
            switch status {
            case 200:
                guard let parsed = try? StrictJSON.parse(body, byteLimit: StrictJSON.byteLimit),
                      let root = parsed.object,
                      let homeserver = root["m.homeserver"]?.object,
                      let rawBase = homeserver["base_url"]?.string else {
                    throw .protocolViolation
                }
                let normalized = rawBase.hasSuffix("/") ? String(rawBase.dropLast()) : rawBase
                do {
                    try IssuerAdmission.validateOrigin(normalized, loopback: loopback)
                } catch {
                    throw .protocolViolation
                }
                return normalized
            case 404:
                return defaultOrigin
            case 429:
                throw .rateLimited
            case 500...599:
                throw .serviceUnavailable
            default:
                throw .protocolViolation
            }
        }
    }

    /// Resolves canonical Kodera channel alias `#kodera-ch-{channelId}:{serverName}` via Matrix directory API.
    public func resolveChannelRoomId(
        homeserverOrigin: String,
        matrixAccessToken: String,
        channelId: String,
        serverName: String
    ) async throws(MatrixClientFailure) -> MatrixRoomId {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        guard TrustPolicy.canonicalNonNilUUID(channelId),
              let validatedServer = try? MatrixServerName(serverName),
              let alias = try? MatrixRoomAlias("#kodera-ch-\(channelId):\(validatedServer.rawValue)") else {
            throw .invalidInput
        }
        let encodedAlias = Self.percentEncodePathSegment(alias.rawValue)
        guard let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/directory/room/\(encodedAlias)") else {
            throw .invalidInput
        }
        let root = try await matrixJSONRequest(
            url: url,
            method: "GET",
            matrixAccessToken: matrixAccessToken,
            jsonBody: nil
        )
        guard let rawRoomId = root["room_id"]?.string,
              let roomId = try? MatrixRoomId(rawRoomId) else {
            throw .protocolViolation
        }
        return roomId
    }

    /// The account-wide filter of the workspace's first sync: every joined room's security state (limit 16)
    /// and newest event, no presence, receipts or account data.
    public static func workspaceSyncFilterJSON() throws(MatrixClientFailure) -> String {
        let filter: [String: Any] = ["room": [
            "state": ["types": ["m.room.encryption", "io.kodera.room.security", "io.kodera.room.confidential"], "limit": 16],
            "timeline": ["limit": 1], "ephemeral": ["types": []], "account_data": ["types": []],
        ], "presence": ["types": []], "account_data": ["types": []]]
        return try serializeSyncFilter(filter)
    }

    public func setPusher(_ registration: MatrixPusherRegistration, session: PersistedMatrixSession)
        async throws(MatrixClientFailure) {
        try validateHomeserverOriginAndToken(homeserverOrigin: session.homeserverOrigin, matrixAccessToken: session.accessToken)
        guard let url = URL(string: "\(session.homeserverOrigin)/_matrix/client/v3/pushers/set") else {
            throw .invalidInput
        }
        _ = try await matrixJSONRequest(url: url, method: "POST", matrixAccessToken: session.accessToken,
                                       jsonBody: registration.requestBody(loopback: loopback))
    }

    public func deletePusher(pushKey: String, appId: String, session: PersistedMatrixSession)
        async throws(MatrixClientFailure) {
        try validateHomeserverOriginAndToken(homeserverOrigin: session.homeserverOrigin, matrixAccessToken: session.accessToken)
        guard let url = URL(string: "\(session.homeserverOrigin)/_matrix/client/v3/pushers/set") else {
            throw .invalidInput
        }
        _ = try await matrixJSONRequest(
            url: url,
            method: "POST",
            matrixAccessToken: session.accessToken,
            jsonBody: try MatrixPusherRegistration.deleteBody(pushKey: pushKey, appId: appId)
        )
    }

    public static func setPusherStandalone(
        _ registration: MatrixPusherRegistration,
        homeserverOrigin: String,
        matrixAccessToken: String,
        loopback: LoopbackPolicy = .refuse,
        protocolClass: URLProtocol.Type? = nil,
        timeout: TimeInterval = 8.0,
        fence: SessionFence? = nil
    ) async -> Bool {
        guard (try? IssuerAdmission.validateOrigin(homeserverOrigin, loopback: loopback)) != nil,
              MatrixSessionExchangeEndpoint.validToken(matrixAccessToken),
              let body = try? registration.requestBody(loopback: loopback),
              let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/pushers/set") else { return false }
        let reply = await MatrixHTTPTransport(
            protocolClass: protocolClass,
            timeout: timeout,
            maxResponseBytes: StrictJSON.byteLimit,
            fence: fence
        ).perform(
            url: url,
            method: "POST",
            bearerToken: matrixAccessToken,
            headers: ["Accept": "application/json", "Content-Type": "application/json", "Cache-Control": "no-store"],
            body: body
        )
        if case let .response(status, _) = reply, (200...299).contains(status) {
            return true
        }
        return false
    }

    /// Standalone Matrix pusher deletion (`kind: null`) usable during sign-out or deferred cleanup replay.
    /// Returns `true` when deleted or definitively terminal (`200`/`204`/`403`/`404`/`410`, or `401 M_UNKNOWN_TOKEN`).
    public static func deletePusherStandalone(
        homeserverOrigin: String,
        matrixAccessToken: String,
        pushKey: String,
        appId: String,
        loopback: LoopbackPolicy = .refuse,
        protocolClass: URLProtocol.Type? = nil,
        timeout: TimeInterval = 5.0,
        fence: SessionFence? = nil
    ) async -> Bool {
        guard (try? IssuerAdmission.validateOrigin(homeserverOrigin, loopback: loopback)) != nil,
              MatrixSessionExchangeEndpoint.validToken(matrixAccessToken),
              let body = try? MatrixPusherRegistration.deleteBody(pushKey: pushKey, appId: appId),
              let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/pushers/set") else { return true }
        let reply = await MatrixHTTPTransport(
            protocolClass: protocolClass,
            timeout: timeout,
            maxResponseBytes: StrictJSON.byteLimit,
            fence: fence
        ).perform(
            url: url,
            method: "POST",
            bearerToken: matrixAccessToken,
            headers: ["Accept": "application/json", "Content-Type": "application/json", "Cache-Control": "no-store"],
            body: body
        )
        switch reply {
        case .response(200, _), .response(204, _), .response(403, _), .response(404, _), .response(410, _):
            return true
        case let .response(401, responseBody):
            if let root = (try? StrictJSON.parse(responseBody, byteLimit: StrictJSON.byteLimit))?.object,
               let errcode = root["errcode"]?.string,
               errcode == "M_UNKNOWN_TOKEN" || errcode == "M_MISSING_TOKEN" {
                return true
            }
            return false
        default:
            return false
        }
    }

    /// The workspace's first `/sync`, before any room opens (SRV-ADR-0027 "At app start"). Bounded like a room
    /// sync (`<= 262,144` bytes); returns `next_batch`.
    public func syncAccount(homeserverOrigin: String, matrixAccessToken: String) async throws(MatrixClientFailure) -> String {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        let encodedFilter = Self.percentEncodeQueryComponent(try Self.workspaceSyncFilterJSON())
        guard let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/sync?filter=\(encodedFilter)&timeout=0") else {
            throw .invalidInput
        }
        let root = try await matrixJSONRequest(
            url: url,
            method: "GET",
            matrixAccessToken: matrixAccessToken,
            jsonBody: nil,
            responseByteLimit: Self.syncResponseByteLimit
        )
        guard let nextBatch = root["next_batch"]?.string, !nextBatch.isEmpty, nextBatch.utf8.count <= 256 else {
            throw .protocolViolation
        }
        return nextBatch
    }

    /// Runs a bounded Matrix `/sync` (`timeline.limit: 25`, security state limit 16, `<= 262,144` bytes).
    /// `beforeRequest` runs once this sync's turn came (a queued sync may wait behind another), right before
    /// the request is built and the bearer leaves; it throws to send nothing.
    public func sync(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        since: String? = nil,
        beforeRequest: (@Sendable () throws(MatrixClientFailure) -> Void)? = nil
    ) async throws(MatrixClientFailure) -> MatrixSyncBatch {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        if let since {
            guard !since.isEmpty, since.utf8.count <= 256, since.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else {
                throw .invalidInput
            }
        }
        guard (try? MatrixRoomId(roomId)) != nil else { throw .invalidInput }
        await self.acquireSync()
        defer { self.releaseSync() }
        try beforeRequest?()
        // A queued incremental reader may have captured its cursor before another reader failed.
        let since = self.security[self.securityKey(homeserverOrigin, roomId)]?.matrixKnown == true ? since : nil
        var completed = false
        defer {
            if !completed { security[securityKey(homeserverOrigin, roomId)]?.matrixKnown = false }
        }
        if since == nil { security[securityKey(homeserverOrigin, roomId)]?.matrixKnown = false }
        let encodedFilter = Self.percentEncodeQueryComponent(try Self.boundedSyncFilterJSON(roomId: roomId))
        var query = "filter=\(encodedFilter)&timeout=0"
        if let since {
            query += "&since=\(Self.percentEncodeQueryComponent(since))"
        }
        guard let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/sync?\(query)") else {
            throw .invalidInput
        }
        let root = try await matrixJSONRequest(
            url: url,
            method: "GET",
            matrixAccessToken: matrixAccessToken,
            jsonBody: nil,
            responseByteLimit: Self.syncResponseByteLimit
        )
        guard let nextBatch = root["next_batch"]?.string, !nextBatch.isEmpty else {
            throw .protocolViolation
        }
        var roomDeltas: [String: MatrixRoomSyncDelta] = [:]
        if let rawRooms = root["rooms"] {
            guard let roomsObject = rawRooms.object else { throw .protocolViolation }
            if let rawLeave = roomsObject["leave"] {
                guard let leaveObject = rawLeave.object else { throw .protocolViolation }
                if leaveObject[roomId] != nil {
                    security[securityKey(homeserverOrigin, roomId)]?.matrixKnown = false
                }
            }
            if let rawJoin = roomsObject["join"], rawJoin.object == nil {
                throw .protocolViolation
            }
        }
        var observedEncryptedRooms: Set<String> = []
        var observedAlgorithms: [String: String] = [:]
        if let joinedRooms = root["rooms"]?.object?["join"]?.object {
            for (roomKey, roomVal) in joinedRooms {
                guard roomKey == roomId, let roomObject = roomVal.object else { throw .protocolViolation }
                if root["rooms"]?.object?["leave"]?.object?[roomId] != nil {
                    throw .protocolViolation
                }
                if let rawTimeline = roomObject["timeline"] {
                    guard let tlObject = rawTimeline.object,
                          tlObject["events"] == nil || tlObject["events"]?.array != nil else {
                        throw .protocolViolation
                    }
                }
                let timelineObj = roomObject["timeline"]?.object
                let rawEvents = timelineObj?["events"]?.array ?? []
                if let rawState = roomObject["state"] {
                    guard let stateObject = rawState.object,
                          stateObject["events"] == nil || stateObject["events"]?.array != nil else {
                        let key = securityKey(homeserverOrigin, roomId)
                        var state = security[key] ?? RoomSecurity(corePublic: false)
                        state.matrixKnown = false
                        state.blocked = true
                        security[key] = state
                        throw .protocolViolation
                    }
                }
                let stateEvents = roomObject["state"]?.object?["events"]?.array
                guard rawEvents.count <= Self.syncTimelineLimit, (stateEvents?.count ?? 0) < 16 else { throw .protocolViolation }
                let key = securityKey(homeserverOrigin, roomId)
                var state = security[key] ?? RoomSecurity(corePublic: false)
                if since == nil { state.matrixKnown = stateEvents != nil }
                // Only security event types are requested; malformed or unclassified entries also block plaintext.
                if stateEvents?.isEmpty == false { state.blocked = true }
                for event in (stateEvents ?? []) + rawEvents {
                    guard let eventObj = event.object else { throw .protocolViolation }
                    if let rawType = eventObj["type"], rawType.string == nil { throw .protocolViolation }
                    let type = eventObj["type"]?.string
                    if ["m.room.encryption", "m.room.encrypted", "io.kodera.room.security", "io.kodera.room.confidential"].contains(type) {
                        // These boundaries require encrypted transport; unknown classifications also fail closed.
                        state.blocked = true
                        observedEncryptedRooms.insert(roomKey)
                        if type == "m.room.encryption",
                           let rawAlgorithm = eventObj["content"]?.object?["algorithm"]?.string?
                            .trimmingCharacters(in: .whitespacesAndNewlines),
                           !rawAlgorithm.isEmpty {
                            observedAlgorithms[roomKey] = rawAlgorithm
                        }
                    }
                }
                security[key] = state
                let limited: Bool
                if let limVal = timelineObj?["limited"], case let .boolean(b) = limVal {
                    limited = b
                } else {
                    limited = false
                }
                let prevBatch = timelineObj?["prev_batch"]?.string
                roomDeltas[roomKey] = MatrixRoomSyncDelta(
                    events: rawEvents.compactMap(Self.decodeTimelineEvent),
                    limited: limited,
                    prevBatch: prevBatch
                )
            }
        }
        var batch = MatrixSyncBatch(nextBatch: nextBatch, roomDeltas: roomDeltas)
        batch.encryptedRooms = observedEncryptedRooms
        batch.roomEncryptionAlgorithms = observedAlgorithms
        if (try? requirePlaintextAllowed(origin: homeserverOrigin, roomId: roomId)) != nil { batch.plaintextAllowedRooms.insert(roomId) }
        if !batch.plaintextAllowedRooms.contains(roomId) { batch.authorityLostRooms.insert(roomId) }
        completed = true
        return batch
    }

    /// Backfills timeline messages prior to `fromToken` (`dir=b`) when an incremental `/sync` reports `limited: true`.
    public func fetchRoomMessages(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        fromToken: String,
        limit: Int = syncTimelineLimit
    ) async throws(MatrixClientFailure) -> [MatrixRawTimelineEvent] {
        try await self.fetchRoomMessagePage(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken,
            roomId: roomId, fromToken: fromToken, toToken: nil, limit: limit).events
    }

    public func fetchRoomMessagePage(
        homeserverOrigin: String, matrixAccessToken: String, roomId: String,
        fromToken: String, toToken: String?, limit: Int
    ) async throws(MatrixClientFailure) -> MatrixTimelinePage {
        try self.validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        func validToken(_ value: String) -> Bool {
            !value.isEmpty && value.utf8.count <= 256 && value.utf8.allSatisfy { $0 >= 0x21 && $0 <= 0x7E }
        }
        guard (try? MatrixRoomId(roomId)) != nil, validToken(fromToken),
              toToken.map(validToken) ?? true, (1...50).contains(limit) else { throw .invalidInput }
        let encodedRoom = Self.percentEncodePathSegment(roomId)
        var query = "from=\(Self.percentEncodeQueryComponent(fromToken))&dir=b&limit=\(limit)"
        if let toToken { query += "&to=\(Self.percentEncodeQueryComponent(toToken))" }
        guard let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/rooms/\(encodedRoom)/messages?\(query)") else { throw .invalidInput }
        let root = try await self.matrixJSONRequest(url: url, method: "GET", matrixAccessToken: matrixAccessToken,
            jsonBody: nil, responseByteLimit: Self.syncResponseByteLimit)
        guard let chunk = root["chunk"]?.array, chunk.count <= limit else { throw .protocolViolation }
        let end = root["end"]?.string
        if let rawEnd = root["end"], rawEnd.string == nil || !validToken(rawEnd.string ?? "") { throw .protocolViolation }
        return MatrixTimelinePage(events: chunk.compactMap(Self.decodeTimelineEvent).reversed(), endToken: end)
    }

    public static let defaultSsoCallbackURI = "io.kodera.app:/oauth2redirect"
    public static let ssoCallbackScheme = "io.kodera.app"

    /// Builds `{homeserverOrigin}/_matrix/client/v3/login/sso/redirect?redirectUrl=...` with a 32-byte cryptographic `state`.
    public static func buildSsoRedirectRequest(
        homeserverOrigin: String,
        callbackBaseURI: String = MatrixRoomClient.defaultSsoCallbackURI,
        state explicitState: String? = nil,
        loopback: LoopbackPolicy
    ) throws(MatrixClientFailure) -> MatrixSsoRedirectRequest {
        do {
            try IssuerAdmission.validateOrigin(homeserverOrigin, loopback: loopback)
        } catch {
            throw .invalidInput
        }
        guard var callbackComponents = URLComponents(string: callbackBaseURI),
              callbackComponents.scheme == ssoCallbackScheme,
              callbackComponents.path == "/oauth2redirect",
              callbackComponents.host == nil || callbackComponents.host?.isEmpty == true,
              callbackComponents.fragment == nil else {
            throw .invalidInput
        }
        let state: String
        if let explicitState {
            guard isValidSsoState(explicitState) else { throw .invalidInput }
            state = explicitState
        } else {
            let randomBytes = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
            state = KoderaMobileFfiBridge.encodeHex(randomBytes)
        }
        var items = (callbackComponents.queryItems ?? []).filter {
            $0.name != "state" && $0.name != "loginToken"
        }
        items.append(URLQueryItem(name: "state", value: state))
        callbackComponents.queryItems = items
        guard let callbackURI = callbackComponents.string else {
            throw .invalidInput
        }
        let encodedRedirect = Self.percentEncodeQueryComponent(callbackURI)
        guard let ssoRedirectURL = URL(
            string: "\(homeserverOrigin)/_matrix/client/v3/login/sso/redirect?redirectUrl=\(encodedRedirect)"
        ) else {
            throw .invalidInput
        }
        return MatrixSsoRedirectRequest(
            homeserverOrigin: homeserverOrigin,
            ssoRedirectURL: ssoRedirectURL,
            callbackURI: callbackURI,
            state: state
        )
    }

    /// Strips `loginToken` and `state` from `rawCallbackURI` immediately, verifies `state == expectedState`
    /// in constant time, and returns the single-use `MatrixSsoTokenGrant`.
    public static func consumeSsoCallbackURI(
        _ rawCallbackURI: String,
        expectedState: String
    ) throws(MatrixClientFailure) -> MatrixSsoTokenGrant {
        guard isValidSsoState(expectedState),
              rawCallbackURI.utf8.count <= 4096,
              var components = URLComponents(string: rawCallbackURI),
              components.scheme == ssoCallbackScheme,
              components.path == "/oauth2redirect",
              components.host == nil || components.host?.isEmpty == true else {
            throw .protocolViolation
        }
        let queryItems = components.queryItems ?? []
        let loginToken = queryItems.first(where: { $0.name == "loginToken" })?.value
        let returnedState = queryItems.first(where: { $0.name == "state" })?.value

        // Immediately strip both `loginToken` and `state` before any further validation.
        let remaining = queryItems.filter { $0.name != "loginToken" && $0.name != "state" }
        components.queryItems = remaining.isEmpty ? nil : remaining
        let redactedURI = components.string ?? defaultSsoCallbackURI

        guard let returnedState,
              constantTimeEquals(returnedState, expectedState),
              let loginToken,
              !loginToken.isEmpty,
              loginToken.utf8.count <= 4096,
              loginToken.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else {
            throw .forbidden
        }
        return MatrixSsoTokenGrant(loginToken: loginToken, redactedCallbackURI: redactedURI)
    }

    /// Authenticates with Synapse via OIDC SSO (`/_matrix/client/v3/login/sso/redirect` -> single-use `loginToken`
    /// -> `POST /_matrix/client/v3/login` with `m.login.token` and `refresh_token: true`), validating
    /// `@<expectedSubject>:<serverName>` against the OIDC `sub` identity and revoking any issued Matrix token
    /// via `/_matrix/client/v3/logout` if validation or session fencing fails while the origin is authorized.
    public func authenticateWithSso(
        homeserverOrigin: String,
        serverName: String,
        deviceId: String,
        expectedSubject: String,
        ssoAuthorizer: MatrixSsoAuthorizer,
        callbackBaseURI: String = MatrixRoomClient.defaultSsoCallbackURI,
        beforePresent: (@Sendable () throws(MatrixClientFailure) -> Void)? = nil,
        beginPresentation: (@Sendable (MatrixSsoPresentationLease) -> MatrixClientFailure?)? = nil,
        beforeLogin: (@Sendable () throws(MatrixClientFailure) -> Void)? = nil,
        shouldLogout: (@Sendable () -> Bool)? = nil
    ) async throws(MatrixClientFailure) -> PersistedMatrixSession {
        try fence.checkActive()
        guard (try? MatrixServerName(serverName)) != nil,
              Kdv1SessionVaultCodec.isValidVaultDeviceId(deviceId),
              Self.isValidExpectedOidcSubject(expectedSubject) else {
            throw .invalidInput
        }
        let redirectRequest = try Self.buildSsoRedirectRequest(
            homeserverOrigin: homeserverOrigin,
            callbackBaseURI: callbackBaseURI,
            loopback: loopback
        )
        // Right before the sheet: whatever ended while this call waited to get here opens no sheet. The same
        // check goes with the task, for the authorizer to run again where it presents (`MatrixSsoPresentation`).
        try beforePresent?()
        let grant: MatrixSsoTokenGrant
        do {
            var refusal: (@Sendable () -> MatrixClientFailure?)?
            if let beforePresent {
                refusal = { () -> MatrixClientFailure? in
                    do throws(MatrixClientFailure) {
                        try beforePresent()
                        return nil
                    } catch {
                        return error
                    }
                }
            }
            // `beginPresentation` goes with the task too: the authorizer admits its sheet and registers it to be
            // cancelled in one step (`MatrixSsoPresentation.begin`), so a `403` recorded after that check, from
            // any thread, still cancels the sheet before or after it starts.
            grant = try await MatrixSsoPresentation.$refusal.withValue(refusal) {
                try await MatrixSsoPresentation.$admit.withValue(beginPresentation) {
                    try await ssoAuthorizer(redirectRequest)
                }
            }
        } catch let failure as MatrixClientFailure {
            throw failure
        } catch {
            throw .identityUnavailable
        }
        try fence.checkActive()
        // The sheet may have stayed open a long time: whatever ended meanwhile stops the login before it is sent.
        try beforeLogin?()
        guard !grant.loginToken.isEmpty,
              grant.loginToken.utf8.count <= 4096,
              grant.loginToken.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else {
            throw .invalidInput
        }

        let loginPayload: [String: Any] = [
            "type": "m.login.token",
            "token": grant.loginToken,
            "refresh_token": true,
            "initial_device_display_name": "Kodera",
            "device_id": deviceId,
        ]
        guard let body = try? JSONSerialization.data(withJSONObject: loginPayload),
              let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/login") else {
            throw .invalidInput
        }

        let httpResult = await MatrixHTTPTransport(
            protocolClass: protocolClass,
            timeout: timeout,
            maxResponseBytes: StrictJSON.byteLimit,
            fence: fence
        ).perform(
            url: url,
            method: "POST",
            bearerToken: nil,
            headers: [
                "Accept": "application/json",
                "Content-Type": "application/json",
                "Cache-Control": "no-store",
            ],
            body: body
        )

        switch httpResult {
        case .redirected, .tooLarge:
            if fence.isInvalidated { throw .signedOut }
            throw .protocolViolation
        case let .failure(reason):
            if fence.isInvalidated { throw .signedOut }
            throw .transport(reason)
        case let .response(status, responseBody):
            switch status {
            case 200:
                guard let parsed = try? StrictJSON.parse(responseBody, byteLimit: StrictJSON.byteLimit),
                      let root = parsed.object else {
                    if fence.isInvalidated { throw .signedOut }
                    throw .protocolViolation
                }
                let rawAccessToken = root["access_token"]?.string
                func refuseAndLogout(_ failure: MatrixClientFailure) async throws(MatrixClientFailure) -> Never {
                    if let shouldLogout, !shouldLogout() { throw .serviceUnavailable }
                    if let token = rawAccessToken, !token.isEmpty {
                        await logout(homeserverOrigin: homeserverOrigin, matrixAccessToken: token,
                                     shouldLogout: shouldLogout)
                    }
                    throw failure
                }

                if fence.isInvalidated {
                    try await refuseAndLogout(.signedOut)
                }
                guard let userId = root["user_id"]?.string,
                      let accessToken = rawAccessToken,
                      !accessToken.isEmpty,
                      let returnedDeviceId = root["device_id"]?.string else {
                    try await refuseAndLogout(.protocolViolation)
                }
                guard userId.hasPrefix("@"),
                      let colon = userId.firstIndex(of: ":"),
                      colon > userId.index(after: userId.startIndex) else {
                    try await refuseAndLogout(.forbidden)
                }
                let localpart = String(userId[userId.index(after: userId.startIndex)..<colon])
                let hsPart = String(userId[userId.index(after: colon)...])
                guard localpart == expectedSubject, hsPart == serverName else {
                    try await refuseAndLogout(.forbidden)
                }
                guard let refreshToken = root["refresh_token"]?.string, !refreshToken.isEmpty else {
                    try await refuseAndLogout(.protocolViolation)
                }
                do {
                    return try PersistedMatrixSession(
                        homeserverOrigin: homeserverOrigin,
                        serverName: serverName,
                        userId: userId,
                        deviceId: returnedDeviceId,
                        accessToken: accessToken,
                        refreshToken: refreshToken
                    )
                } catch {
                    try await refuseAndLogout(.protocolViolation)
                }
            case 401:
                if fence.isInvalidated { throw .signedOut }
                throw .unauthorized
            case 403:
                if fence.isInvalidated { throw .signedOut }
                throw .forbidden
            case 404:
                if fence.isInvalidated { throw .signedOut }
                throw .notFound
            case 413:
                if fence.isInvalidated { throw .signedOut }
                throw .payloadTooLarge
            case 429:
                if fence.isInvalidated { throw .signedOut }
                throw .rateLimited
            case 500...599:
                if fence.isInvalidated { throw .signedOut }
                throw .serviceUnavailable
            default:
                if fence.isInvalidated { throw .signedOut }
                throw .protocolViolation
            }
        }
    }

    /// Rotates an expired Matrix access token via `/_matrix/client/v3/refresh`.
    public func refreshSession(
        homeserverOrigin: String,
        refreshToken: String
    ) async throws(MatrixClientFailure) -> (accessToken: String, refreshToken: String?) {
        try fence.checkActive()
        do {
            try IssuerAdmission.validateOrigin(homeserverOrigin, loopback: loopback)
        } catch {
            throw .invalidInput
        }
        guard !refreshToken.isEmpty,
              refreshToken.utf8.count <= 4096,
              refreshToken.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }),
              let body = try? JSONSerialization.data(withJSONObject: ["refresh_token": refreshToken]),
              let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/refresh") else {
            throw .invalidInput
        }
        let root = try await matrixUnauthenticatedJSONRequest(url: url, method: "POST", jsonBody: body)
        guard let newAccess = root["access_token"]?.string, !newAccess.isEmpty else {
            throw .protocolViolation
        }
        return (newAccess, root["refresh_token"]?.string)
    }

    /// Best-effort Matrix device logout (`/logout`) on explicit sign-out.
    public func logout(
        homeserverOrigin: String, matrixAccessToken: String, shouldLogout: (@Sendable () -> Bool)? = nil
    ) async {
        if let shouldLogout, !shouldLogout() { return }
        await Self.logoutStandalone(
            homeserverOrigin: homeserverOrigin,
            matrixAccessToken: matrixAccessToken,
            loopback: loopback,
            protocolClass: protocolClass,
            timeout: min(timeout, 3.0),
            shouldLogout: shouldLogout
        )
    }

    /// Standalone best-effort Matrix `/logout` usable during sign-out even after a channel view closed.
    public static func logoutStandalone(
        homeserverOrigin: String,
        matrixAccessToken: String,
        loopback: LoopbackPolicy,
        protocolClass: URLProtocol.Type? = nil,
        timeout: TimeInterval = 3.0,
        shouldLogout: (@Sendable () -> Bool)? = nil
    ) async {
        _ = await logoutConfirmed(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken,
                                  loopback: loopback, protocolClass: protocolClass, timeout: timeout,
                                  shouldLogout: shouldLogout)
    }

    /// The logout endpoint accepts a known expired credential. A soft logout still owns its device.
    public static func logoutConfirmed(
        homeserverOrigin: String, matrixAccessToken: String, loopback: LoopbackPolicy,
        protocolClass: URLProtocol.Type? = nil, timeout: TimeInterval = 3, fence: SessionFence? = nil,
        shouldLogout: (@Sendable () -> Bool)? = nil
    ) async -> Bool {
        guard (try? IssuerAdmission.validateOrigin(homeserverOrigin, loopback: loopback)) != nil,
              MatrixSessionExchangeEndpoint.validToken(matrixAccessToken),
              let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/logout") else { return false }
        if let shouldLogout, !shouldLogout() { return false }
        let reply = await MatrixHTTPTransport(protocolClass: protocolClass, timeout: timeout,
                                              maxResponseBytes: StrictJSON.byteLimit, fence: fence).perform(
            url: url, method: "POST", bearerToken: matrixAccessToken,
            headers: ["Accept": "application/json", "Content-Type": "application/json", "Cache-Control": "no-store"],
            body: Data("{}".utf8))
        switch reply {
        case .response(200, _): return true
        case let .response(401, body):
            return isDeletedDeviceResponse(body, byteLimit: StrictJSON.byteLimit)
        default: return false
        }
    }

    private static func isDeletedDeviceResponse(_ body: Data, byteLimit: Int) -> Bool {
        guard let response = (try? StrictJSON.parse(body, byteLimit: byteLimit))?.object,
              response["errcode"]?.string == "M_UNKNOWN_TOKEN" else { return false }
        switch response["soft_logout"] {
        case nil, .some(.boolean(false)): return true
        default: return false
        }
    }

    /// Sends `m.room.message` (`m.text`) with an idempotent `UUIDv7` transaction ID, optional `m.in_reply_to`,
    /// and optional validated `io.kodera.attachments` references.
    public func sendTextMessage(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        transactionId: String,
        body: String,
        replyToEventId: String? = nil,
        attachments: [AttachmentMetadataRef] = []
    ) async throws(MatrixClientFailure) -> String {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        guard (try? MatrixRoomId(roomId)) != nil,
              (try? UuidV7Identifier(parsing: transactionId)) != nil,
              attachments.count <= AttachmentMetadataRef.maxRefsPerMessage else {
            throw .invalidInput
        }
        let trimmedBody = body.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedBody.isEmpty || !attachments.isEmpty else {
            throw .invalidInput
        }
        if let replyToEventId {
            guard Self.isValidMatrixEventId(replyToEventId) else { throw .invalidInput }
        }

        let effectiveBody: String
        if attachments.isEmpty {
            effectiveBody = body
        } else if trimmedBody.isEmpty {
            effectiveBody = AttachmentMetadataRef.fallbackBody(for: attachments)
        } else {
            effectiveBody = body + "\n\n" + AttachmentMetadataRef.fallbackBody(for: attachments)
        }

        var payload: [String: Any] = [
            "msgtype": "m.text",
            "body": effectiveBody,
        ]
        if let replyToEventId {
            payload["m.relates_to"] = [
                "m.in_reply_to": ["event_id": replyToEventId]
            ]
        }
        if !attachments.isEmpty {
            payload[AttachmentMetadataRef.matrixFieldName] = attachments.map { ref in
                [
                    "id": ref.id,
                    "filename": ref.filename,
                    "contentType": ref.contentType.rawValue,
                    "sizeBytes": ref.sizeBytes,
                ] as [String: Any]
            }
        }
        return try await putRoomEvent(
            homeserverOrigin: homeserverOrigin,
            matrixAccessToken: matrixAccessToken,
            roomId: roomId,
            eventType: "m.room.message",
            transactionId: transactionId,
            payloadObject: payload
        )
    }

    /// Sends an `m.replace` message edit event.
    public func editMessage(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        transactionId: String,
        targetEventId: String,
        newBody: String
    ) async throws(MatrixClientFailure) -> String {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        let trimmed = newBody.trimmingCharacters(in: .whitespacesAndNewlines)
        guard (try? MatrixRoomId(roomId)) != nil,
              (try? UuidV7Identifier(parsing: transactionId)) != nil,
              Self.isValidMatrixEventId(targetEventId),
              !trimmed.isEmpty else {
            throw .invalidInput
        }
        let payload: [String: Any] = [
            "msgtype": "m.text",
            "body": "* \(newBody)",
            "m.new_content": [
                "msgtype": "m.text",
                "body": newBody,
            ],
            "m.relates_to": [
                "rel_type": "m.replace",
                "event_id": targetEventId,
            ],
        ]
        return try await putRoomEvent(
            homeserverOrigin: homeserverOrigin,
            matrixAccessToken: matrixAccessToken,
            roomId: roomId,
            eventType: "m.room.message",
            transactionId: transactionId,
            payloadObject: payload
        )
    }

    /// Redacts a room message or reaction event.
    public func redactEvent(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        transactionId: String,
        targetEventId: String,
        reason: String? = nil
    ) async throws(MatrixClientFailure) -> String {
        try requirePlaintextAllowed(origin: homeserverOrigin, roomId: roomId)
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        guard (try? MatrixRoomId(roomId)) != nil,
              (try? UuidV7Identifier(parsing: transactionId)) != nil,
              Self.isValidMatrixEventId(targetEventId) else {
            throw .invalidInput
        }
        var payloadObject: [String: Any] = [:]
        if let reason, !reason.isEmpty {
            guard reason.count <= 255 else { throw .invalidInput }
            payloadObject["reason"] = reason
        }
        guard let body = try? JSONSerialization.data(withJSONObject: payloadObject),
              body.count <= StrictJSON.byteLimit else {
            throw .payloadTooLarge
        }
        let encodedRoom = Self.percentEncodePathSegment(roomId)
        let encodedTarget = Self.percentEncodePathSegment(targetEventId)
        guard let url = URL(
            string: "\(homeserverOrigin)/_matrix/client/v3/rooms/\(encodedRoom)/redact/\(encodedTarget)/\(transactionId)"
        ) else {
            throw .invalidInput
        }
        let root = try await matrixJSONRequest(
            url: url,
            method: "PUT",
            matrixAccessToken: matrixAccessToken,
            jsonBody: body
        )
        guard let eventId = root["event_id"]?.string, Self.isValidMatrixEventId(eventId) else {
            throw .protocolViolation
        }
        return eventId
    }

    /// Sends a single-grapheme `m.reaction` (`m.annotation`) event.
    public func sendReaction(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        transactionId: String,
        targetEventId: String,
        emojiKey: String
    ) async throws(MatrixClientFailure) -> String {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        guard (try? MatrixRoomId(roomId)) != nil,
              (try? UuidV7Identifier(parsing: transactionId)) != nil,
              Self.isValidMatrixEventId(targetEventId),
              ReactionKeyValidator.isValid(emojiKey) else {
            throw .invalidInput
        }
        let payload: [String: Any] = [
            "m.relates_to": [
                "rel_type": "m.annotation",
                "event_id": targetEventId,
                "key": emojiKey,
            ]
        ]
        return try await putRoomEvent(
            homeserverOrigin: homeserverOrigin,
            matrixAccessToken: matrixAccessToken,
            roomId: roomId,
            eventType: "m.reaction",
            transactionId: transactionId,
            payloadObject: payload
        )
    }

    /// Executes the 3-step Core-scoped attachment upload (`POST .../uploads` -> credential-free `PUT` -> `POST .../complete`).
    public func uploadChannelAttachment(
        organisationId: String,
        channelId: String,
        payload: AttachmentUploadPayload
    ) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        try await uploadAttachment(
            organisationId: organisationId,
            channelId: channelId,
            roomId: nil,
            homeserverOrigin: nil,
            payload: payload,
            onTicketCreated: nil
        )
    }

    /// Core-scoped attachment upload supporting either a Core `channelId` OR a Matrix DM `roomId`.
    /// Enforces fail-closed confidential/encryption checks before every step, even when homeserver origin is uncached.
    public func uploadAttachment(
        organisationId: String,
        channelId: String?,
        roomId: String?,
        homeserverOrigin: String?,
        payload: AttachmentUploadPayload,
        onTicketCreated: (@Sendable (String) -> Void)? = nil
    ) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              (channelId == nil) != (roomId == nil) else {
            throw .invalidInput
        }
        func requireScopePlaintextAllowed() throws(MatrixClientFailure) {
            if let channelId {
                try requireUploadAllowed(organisationId: organisationId, channelId: channelId)
            } else if let roomId {
                // Fail-closed when homeserver origin is uncached or room plaintext was not proven.
                guard let origin = homeserverOrigin else { throw .plaintextForbidden }
                try requirePlaintextAllowed(origin: origin, roomId: roomId)
            } else {
                throw .plaintextForbidden
            }
        }
        if let channelId, !TrustPolicy.canonicalNonNilUUID(channelId) { throw .invalidInput }
        if let roomId, (try? MatrixRoomId(roomId)) == nil { throw .invalidInput }

        try requireScopePlaintextAllowed()
        let sha256Hex = Self.sha256LowercaseHex(payload.data)
        guard let createIdempotency = (try? UuidV7Identifier.mint())?.description,
              let completeIdempotency = (try? UuidV7Identifier.mint())?.description else {
            throw .invalidInput
        }
        var createBodyObject: [String: Any] = [
            "filename": payload.filename,
            "contentType": payload.contentType.rawValue,
            "sizeBytes": payload.data.count,
            "sha256": sha256Hex,
        ]
        if let channelId { createBodyObject["channelId"] = channelId }
        if let roomId { createBodyObject["roomId"] = roomId }
        guard let createBody = try? JSONSerialization.data(withJSONObject: createBodyObject) else {
            throw .invalidInput
        }

        try fence.checkActive()
        let createReply = await coreRequester.post(
            path: "/api/v1/organisations/\(organisationId)/workspace/attachments/uploads",
            jsonBody: createBody,
            idempotencyKey: createIdempotency
        )
        let ticketBody = try unwrapCoreReply(createReply, expectedStatuses: [201])
        let ticket = try Self.decodeUploadTicket(ticketBody, loopback: loopback)
        onTicketCreated?(ticket.attachmentId)

        try fence.checkActive()
        try requireScopePlaintextAllowed()
        let putResponse = await MatrixHTTPTransport(
            protocolClass: protocolClass,
            timeout: timeout,
            maxResponseBytes: StrictJSON.byteLimit,
            fence: fence
        ).perform(
            url: ticket.uploadURL,
            method: "PUT",
            bearerToken: nil,
            headers: ticket.headers,
            body: payload.data
        )
        try fence.checkActive()
        switch putResponse {
        case .redirected, .tooLarge:
            throw .protocolViolation
        case let .failure(reason):
            throw .transport(reason)
        case let .response(status, _):
            guard [200, 201, 204].contains(status) else {
                if status == 413 { throw .payloadTooLarge }
                if status == 429 { throw .rateLimited }
                if (500...599).contains(status) { throw .serviceUnavailable }
                throw .protocolViolation
            }
        }

        try requireScopePlaintextAllowed()
        let completeReply = await coreRequester.post(
            path: "/api/v1/organisations/\(organisationId)/workspace/attachments/\(ticket.attachmentId)/complete",
            jsonBody: Data("{}".utf8),
            idempotencyKey: completeIdempotency
        )
        let completeBody = try unwrapCoreReply(completeReply, expectedStatuses: [200])
        return try Self.decodeCompletedAttachment(
            completeBody,
            expectedAttachmentId: ticket.attachmentId,
            expectedSha256: sha256Hex,
            expectedSizeBytes: payload.data.count
        )
    }

    /// Resolves Core-scoped attachment metadata and short-lived download URL (`GET .../workspace/attachments/{id}`).
    public func resolveAttachmentDownload(
        organisationId: String,
        attachmentId: String
    ) async throws(MatrixClientFailure) -> AttachmentDownloadResolution {
        try fence.checkActive()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(attachmentId) else {
            throw .invalidInput
        }
        let reply = await coreRequester.get(
            path: "/api/v1/organisations/\(organisationId)/workspace/attachments/\(attachmentId)"
        )
        let body = try unwrapCoreReply(reply, expectedStatuses: [200])
        return try Self.decodeDownloadResolution(
            body,
            expectedAttachmentId: attachmentId,
            loopback: loopback
        )
    }

    /// Downloads attachment bytes directly from object storage with zero credentials, zero redirects,
    /// strict byte cap (`min(sizeBytes, 25 MiB)`), and exact byte-length + SHA-256 verification.
    public func downloadAttachmentBytes(
        resolution: AttachmentDownloadResolution,
        expectedSha256: String? = nil,
        expectedSizeBytes: Int? = nil
    ) async throws(MatrixClientFailure) -> Data {
        try fence.checkActive()
        guard (1...AttachmentMetadataRef.maxSizeBytes).contains(resolution.sizeBytes),
              Self.isValidAttachmentStorageURL(resolution.downloadURL, loopback: loopback),
              Self.isLowercaseHex64(resolution.sha256) else {
            throw .protocolViolation
        }
        if let expectedSizeBytes, expectedSizeBytes != resolution.sizeBytes {
            throw .protocolViolation
        }
        if let expectedSha256 {
            guard Self.isLowercaseHex64(expectedSha256),
                  Self.constantTimeEquals(expectedSha256, resolution.sha256) else {
                throw .protocolViolation
            }
        }
        let cap = min(resolution.sizeBytes, AttachmentMetadataRef.maxSizeBytes)
        let result = await MatrixHTTPTransport(
            protocolClass: protocolClass,
            timeout: max(timeout, 30),
            maxResponseBytes: cap,
            fence: fence
        ).perform(
            url: resolution.downloadURL,
            method: "GET",
            bearerToken: nil,
            headers: ["Cache-Control": "no-store"],
            body: nil
        )
        try fence.checkActive()
        switch result {
        case .redirected, .tooLarge:
            throw .protocolViolation
        case let .failure(reason):
            throw .transport(reason)
        case let .response(status, body):
            switch status {
            case 200:
                guard body.count == resolution.sizeBytes else { throw .protocolViolation }
                let actualSha = Self.sha256LowercaseHex(body)
                guard Self.constantTimeEquals(actualSha, resolution.sha256) else {
                    throw .protocolViolation
                }
                if let expectedSha256, !Self.constantTimeEquals(actualSha, expectedSha256) {
                    throw .protocolViolation
                }
                return body
            case 404: throw .notFound
            case 429: throw .rateLimited
            case 500...599: throw .serviceUnavailable
            default: throw .protocolViolation
            }
        }
    }

    /// Cancels an in-flight, uncompleted attachment upload ticket (`DELETE .../workspace/attachments/{id}`).
    public func cancelAttachmentUpload(
        organisationId: String,
        attachmentId: String
    ) async throws(MatrixClientFailure) {
        try fence.checkActive()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(attachmentId) else {
            throw .invalidInput
        }
        let reply = await coreRequester.delete(
            path: "/api/v1/organisations/\(organisationId)/workspace/attachments/\(attachmentId)"
        )
        _ = try unwrapCoreReply(reply, expectedStatuses: [204])
    }

    // MARK: - B3 Matrix Capabilities

    /// Reads homeserver capabilities (`GET /_matrix/client/v3/capabilities`) with fail-closed defaults.
    public func fetchCapabilities(
        homeserverOrigin: String,
        matrixAccessToken: String
    ) async throws(MatrixClientFailure) -> MatrixCapabilities {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        guard let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/capabilities") else {
            throw .invalidInput
        }
        let root = try await matrixJSONRequest(url: url, method: "GET", matrixAccessToken: matrixAccessToken, jsonBody: nil)
        guard let capabilities = root["capabilities"]?.object else { return .failClosed }
        let canChangePassword: Bool
        if let changePw = capabilities["m.change_password"]?.object,
           case let .boolean(enabled) = changePw["enabled"] {
            canChangePassword = enabled
        } else {
            canChangePassword = false
        }
        var defaultRoomVersion: String?
        var availableVersions: [String: String] = [:]
        if let roomVersions = capabilities["m.room_versions"]?.object {
            defaultRoomVersion = roomVersions["default"]?.string
            if let available = roomVersions["available"]?.object {
                for (ver, status) in available {
                    if let statusText = status.string {
                        availableVersions[ver] = statusText
                    }
                }
            }
        }
        return MatrixCapabilities(
            canChangePassword: canChangePassword,
            defaultRoomVersion: defaultRoomVersion,
            availableRoomVersions: availableVersions
        )
    }

    // MARK: - B6 Direct Messages & Directory, B14 Room Invite

    /// Reads `m.direct` account data. ONLY HTTP 404 is treated as an empty map; any other error throws
    /// so callers never overwrite existing direct conversations on transient/auth failures.
    public func getDirectAccountData(
        homeserverOrigin: String,
        matrixAccessToken: String,
        userId: String
    ) async throws(MatrixClientFailure) -> [String: [String]] {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        guard DirectConversations.isMatrixUserId(userId),
              let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/user/\(Self.percentEncodePathSegment(userId))/account_data/m.direct") else {
            throw .invalidInput
        }
        do {
            let root = try await matrixJSONRequest(url: url, method: "GET", matrixAccessToken: matrixAccessToken, jsonBody: nil)
            return Self.decodeDirectMap(root)
        } catch let failure {
            if failure == .notFound {
                return [:]
            }
            throw failure
        }
    }

    /// Writes sanitized `m.direct` account data.
    public func putDirectAccountData(
        homeserverOrigin: String,
        matrixAccessToken: String,
        userId: String,
        map: [String: [String]]
    ) async throws(MatrixClientFailure) {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        guard DirectConversations.isMatrixUserId(userId),
              let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/user/\(Self.percentEncodePathSegment(userId))/account_data/m.direct") else {
            throw .invalidInput
        }
        let sanitized = DirectConversations.sanitizeDirectMap(map)
        guard let body = try? JSONSerialization.data(withJSONObject: sanitized, options: [.sortedKeys]),
              body.count <= StrictJSON.byteLimit else {
            throw .invalidInput
        }
        _ = try await matrixJSONRequest(url: url, method: "PUT", matrixAccessToken: matrixAccessToken, jsonBody: body)
    }

    /// Serializes the entire `GET m.direct -> transform -> PUT m.direct` cycle inside one actor lock.
    /// Any GET failure other than HTTP 404 aborts the write immediately.
    @discardableResult
    public func updateDirectAccountData(
        homeserverOrigin: String,
        matrixAccessToken: String,
        userId: String,
        beforeRequest: (@Sendable () throws(MatrixClientFailure) -> Void)? = nil,
        transform: @Sendable ([String: [String]]) -> [String: [String]]
    ) async throws(MatrixClientFailure) -> [String: [String]] {
        await acquireDirectAccountData()
        defer { releaseDirectAccountData() }
        try beforeRequest?()
        let current = try await getDirectAccountData(
            homeserverOrigin: homeserverOrigin,
            matrixAccessToken: matrixAccessToken,
            userId: userId
        )
        let updated = DirectConversations.sanitizeDirectMap(transform(current))
        try beforeRequest?()
        try await putDirectAccountData(
            homeserverOrigin: homeserverOrigin,
            matrixAccessToken: matrixAccessToken,
            userId: userId,
            map: updated
        )
        return updated
    }

    /// Creates a Synapse-policy-compliant direct message room (`private_chat`, `private`, `is_direct: true`,
    /// no `initial_state` per `kodera_synapse_policy._is_direct_message`).
    ///
    /// Callers MUST follow up with `setRoomHistoryVisibility(..., visibility: "invited")` as a separate
    /// retryable step so an auth retry on history visibility never calls `POST /createRoom` twice.
    public func createDirectRoom(
        homeserverOrigin: String,
        matrixAccessToken: String,
        ownUserId: String,
        invitees: [String]
    ) async throws(MatrixClientFailure) -> String {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        let people: [String]
        do {
            people = try DirectConversations.directPeople(invitees, ownUserId: ownUserId)
        } catch {
            throw .invalidInput
        }
        guard people.allSatisfy({ !DirectConversations.isServiceUserId($0) }) else {
            throw .invalidInput
        }
        guard let createURL = URL(string: "\(homeserverOrigin)/_matrix/client/v3/createRoom") else {
            throw .invalidInput
        }
        let createPayload: [String: Any] = [
            "is_direct": true,
            "invite": people,
            "preset": "private_chat",
            "visibility": "private",
        ]
        guard let createBody = try? JSONSerialization.data(withJSONObject: createPayload, options: [.sortedKeys]) else {
            throw .invalidInput
        }
        let createRoot = try await matrixJSONRequest(
            url: createURL,
            method: "POST",
            matrixAccessToken: matrixAccessToken,
            jsonBody: createBody
        )
        guard let roomId = createRoot["room_id"]?.string, DirectConversations.isMatrixRoomId(roomId) else {
            throw .protocolViolation
        }
        return roomId
    }

    /// Sets `m.room.history_visibility` on a room (idempotent state PUT, safely retryable on auth refresh).
    public func setRoomHistoryVisibility(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        visibility: String = "invited"
    ) async throws(MatrixClientFailure) {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        guard DirectConversations.isMatrixRoomId(roomId),
              ["invited", "joined", "shared", "world_readable"].contains(visibility) else {
            throw .invalidInput
        }
        let encodedRoom = Self.percentEncodePathSegment(roomId)
        guard let stateURL = URL(string: "\(homeserverOrigin)/_matrix/client/v3/rooms/\(encodedRoom)/state/m.room.history_visibility/") else {
            throw .invalidInput
        }
        guard let historyBody = try? JSONSerialization.data(withJSONObject: ["history_visibility": visibility], options: [.sortedKeys]) else {
            throw .invalidInput
        }
        _ = try await matrixJSONRequest(
            url: stateURL,
            method: "PUT",
            matrixAccessToken: matrixAccessToken,
            jsonBody: historyBody
        )
    }

    /// Leaves a Matrix room or declines a pending room invitation (`POST /_matrix/client/v3/rooms/{roomId}/leave`).
    public func leaveRoom(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String
    ) async throws(MatrixClientFailure) {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        guard DirectConversations.isMatrixRoomId(roomId),
              let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/rooms/\(Self.percentEncodePathSegment(roomId))/leave") else {
            throw .invalidInput
        }
        _ = try await matrixJSONRequest(url: url, method: "POST", matrixAccessToken: matrixAccessToken, jsonBody: Data("{}".utf8))
    }

    /// Invites a Matrix user to a room (`POST /_matrix/client/v3/rooms/{roomId}/invite`).
    public func inviteToRoom(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        userId: String
    ) async throws(MatrixClientFailure) {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        guard DirectConversations.isMatrixRoomId(roomId),
              DirectConversations.isMatrixUserId(userId),
              let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/rooms/\(Self.percentEncodePathSegment(roomId))/invite"),
              let body = try? JSONEncoder().encode(["user_id": userId]) else {
            throw .invalidInput
        }
        _ = try await matrixJSONRequest(url: url, method: "POST", matrixAccessToken: matrixAccessToken, jsonBody: body)
    }

    /// Searches the homeserver user directory (`POST /_matrix/client/v3/user_directory/search`),
    /// filtering out invalid IDs, `ownUserId`, and internal service accounts.
    public func searchUserDirectory(
        homeserverOrigin: String,
        matrixAccessToken: String,
        ownUserId: String,
        query: String,
        limit: Int = 30
    ) async throws(MatrixClientFailure) -> [MatrixDirectoryUser] {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        let trimmed = String(query.trimmingCharacters(in: .whitespacesAndNewlines).prefix(80))
        guard trimmed.count >= 2 else { return [] }
        let boundedLimit = min(max(limit, 1), 50)
        guard let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/user_directory/search") else {
            throw .invalidInput
        }
        let payload: [String: Any] = ["search_term": trimmed, "limit": boundedLimit]
        guard let body = try? JSONSerialization.data(withJSONObject: payload, options: [.sortedKeys]) else {
            throw .invalidInput
        }
        let root = try await matrixJSONRequest(url: url, method: "POST", matrixAccessToken: matrixAccessToken, jsonBody: body)
        guard let results = root["results"]?.array else { return [] }
        var seen: Set<String> = []
        var users: [MatrixDirectoryUser] = []
        for entry in results {
            guard let obj = entry.object,
                  let userId = obj["user_id"]?.string,
                  userId != ownUserId,
                  DirectConversations.isMatrixUserId(userId),
                  !DirectConversations.isServiceUserId(userId),
                  seen.insert(userId).inserted else {
                continue
            }
            let displayName = obj["display_name"]?.string?.trimmingCharacters(in: .whitespacesAndNewlines)
            let avatarUrl = obj["avatar_url"]?.string
            users.append(MatrixDirectoryUser(
                userId: userId,
                displayName: (displayName?.isEmpty == false) ? displayName : nil,
                avatarUrl: avatarUrl
            ))
            if users.count >= boundedLimit { break }
        }
        return users
    }

    /// Fetches joined members of a room (`GET /_matrix/client/v3/rooms/{roomId}/joined_members`),
    /// excluding `ownUserId` and internal service accounts.
    public func fetchJoinedMembers(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        ownUserId: String
    ) async throws(MatrixClientFailure) -> [MatrixDirectoryUser] {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        guard DirectConversations.isMatrixRoomId(roomId),
              let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/rooms/\(Self.percentEncodePathSegment(roomId))/joined_members") else {
            throw .invalidInput
        }
        let root = try await matrixJSONRequest(
            url: url,
            method: "GET",
            matrixAccessToken: matrixAccessToken,
            jsonBody: nil,
            responseByteLimit: Self.syncResponseByteLimit
        )
        guard let joined = root["joined"]?.object else { return [] }
        var users: [MatrixDirectoryUser] = []
        for (userId, rawInfo) in joined {
            guard userId != ownUserId,
                  DirectConversations.isMatrixUserId(userId),
                  !DirectConversations.isServiceUserId(userId) else {
                continue
            }
            let info = rawInfo.object
            let displayName = info?["display_name"]?.string?.trimmingCharacters(in: .whitespacesAndNewlines)
            let avatarUrl = info?["avatar_url"]?.string
            users.append(MatrixDirectoryUser(
                userId: userId,
                displayName: (displayName?.isEmpty == false) ? displayName : nil,
                avatarUrl: avatarUrl
            ))
        }
        return users.sorted { ($0.displayName ?? $0.userId).localizedStandardCompare($1.displayName ?? $1.userId) == .orderedAscending }
    }

    /// Scalable direct-message overview sync: filters `rooms` strictly to `directRoomIds` with
    /// `lazy_load_members: true` and `timeline.limit: 1` so large workspaces stay well under the 262 KiB cap.
    public func syncDirectRooms(
        homeserverOrigin: String,
        matrixAccessToken: String,
        directRoomIds: [String],
        ownUserId: String,
        since: String? = nil
    ) async throws(MatrixClientFailure) -> MatrixDirectSyncResult {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        let validRooms = Array(Set(directRoomIds.filter(DirectConversations.isMatrixRoomId))).sorted()
        guard !validRooms.isEmpty else {
            return MatrixDirectSyncResult(nextBatch: since ?? "")
        }
        let filter: [String: Any] = [
            "room": [
                "rooms": validRooms,
                "state": [
                    "lazy_load_members": true,
                    "types": [
                        "m.room.member",
                        "m.room.name",
                        "m.room.encryption",
                        "io.kodera.room.confidential",
                        "io.kodera.room.security",
                    ],
                ],
                "timeline": ["limit": 1],
                "ephemeral": ["types": []],
                "account_data": ["types": []],
            ],
            "presence": ["types": []],
            "account_data": ["types": ["m.direct"]],
        ]
        return try await performDirectSyncRequest(
            homeserverOrigin: homeserverOrigin,
            matrixAccessToken: matrixAccessToken,
            filter: filter,
            allowedJoinedRooms: Set(validRooms),
            ownUserId: ownUserId,
            since: since
        )
    }

    /// Ultra-lightweight sync for `m.direct` account data, pending direct invites (`is_direct == true`),
    /// and left rooms (`rooms.leave`), keeping joined-room timeline/state empty to stay bounded at scale.
    public func syncDirectInvites(
        homeserverOrigin: String,
        matrixAccessToken: String,
        ownUserId: String,
        since: String? = nil
    ) async throws(MatrixClientFailure) -> MatrixDirectSyncResult {
        try validateHomeserverOriginAndToken(homeserverOrigin: homeserverOrigin, matrixAccessToken: matrixAccessToken)
        let filter: [String: Any] = [
            "room": [
                "state": ["lazy_load_members": true, "types": []],
                "timeline": ["limit": 0, "types": []],
                "ephemeral": ["types": []],
                "account_data": ["types": []],
            ],
            "presence": ["types": []],
            "account_data": ["types": ["m.direct"]],
        ]
        return try await performDirectSyncRequest(
            homeserverOrigin: homeserverOrigin,
            matrixAccessToken: matrixAccessToken,
            filter: filter,
            allowedJoinedRooms: nil,
            ownUserId: ownUserId,
            since: since
        )
    }

    private func performDirectSyncRequest(
        homeserverOrigin: String,
        matrixAccessToken: String,
        filter: [String: Any],
        allowedJoinedRooms: Set<String>?,
        ownUserId: String,
        since: String?
    ) async throws(MatrixClientFailure) -> MatrixDirectSyncResult {
        if let since {
            guard !since.isEmpty, since.utf8.count <= 256, since.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else {
                throw .invalidInput
            }
        }
        let encodedFilter = Self.percentEncodeQueryComponent(try Self.serializeSyncFilter(filter))
        var query = "filter=\(encodedFilter)&timeout=0"
        if let since {
            query += "&since=\(Self.percentEncodeQueryComponent(since))"
        }
        guard let url = URL(string: "\(homeserverOrigin)/_matrix/client/v3/sync?\(query)") else {
            throw .invalidInput
        }
        let root = try await matrixJSONRequest(
            url: url,
            method: "GET",
            matrixAccessToken: matrixAccessToken,
            jsonBody: nil,
            responseByteLimit: Self.syncResponseByteLimit
        )
        guard let nextBatch = root["next_batch"]?.string, !nextBatch.isEmpty else {
            throw .protocolViolation
        }
        var parsedDirectMap: [String: [String]]?
        if let accountEvents = root["account_data"]?.object?["events"]?.array {
            for event in accountEvents {
                guard let obj = event.object, obj["type"]?.string == "m.direct",
                      let content = obj["content"]?.object else { continue }
                parsedDirectMap = Self.decodeDirectMap(content)
            }
        }

        var joinedSnapshots: [String: MatrixDirectRoomSnapshot] = [:]
        if let allowed = allowedJoinedRooms,
           let joinRooms = root["rooms"]?.object?["join"]?.object {
            for (roomId, rawRoom) in joinRooms {
                guard allowed.contains(roomId), DirectConversations.isMatrixRoomId(roomId),
                      let roomObj = rawRoom.object else { continue }
                var memberDisplayNames: [String: String] = [:]
                var memberAvatarUrls: [String: String] = [:]
                var isConfidential = isRoomEncryptionBlocked(origin: homeserverOrigin, roomId: roomId)
                var encryptionAlgorithm: String?
                let stateEvents = roomObj["state"]?.object?["events"]?.array ?? []
                let timelineEvents = roomObj["timeline"]?.object?["events"]?.array ?? []
                for event in stateEvents + timelineEvents {
                    guard let obj = event.object, let type = obj["type"]?.string else { continue }
                    if ["m.room.encryption", "m.room.encrypted", "io.kodera.room.confidential", "io.kodera.room.security"].contains(type) {
                        isConfidential = true
                        let key = securityKey(homeserverOrigin, roomId)
                        var sec = security[key] ?? RoomSecurity(corePublic: true)
                        sec.blocked = true
                        security[key] = sec
                        if type == "m.room.encryption",
                           let alg = obj["content"]?.object?["algorithm"]?.string?.trimmingCharacters(in: .whitespacesAndNewlines),
                           !alg.isEmpty {
                            encryptionAlgorithm = alg
                        }
                    } else if type == "m.room.member",
                              let stateKey = obj["state_key"]?.string,
                              DirectConversations.isMatrixUserId(stateKey),
                              let content = obj["content"]?.object {
                        if let name = content["displayname"]?.string?.trimmingCharacters(in: .whitespacesAndNewlines),
                           !name.isEmpty {
                            memberDisplayNames[stateKey] = name
                        }
                        if let avatar = content["avatar_url"]?.string, !avatar.isEmpty {
                            memberAvatarUrls[stateKey] = avatar
                        }
                    }
                }
                let unreadCount: Int
                if let rawUnread = roomObj["unread_notifications"]?.object?["notification_count"]?.integer,
                   let count = Int(exactly: rawUnread), count >= 0 {
                    unreadCount = count
                } else {
                    unreadCount = 0
                }
                var lastBody: String?
                var lastSender: String?
                var lastTs: Int64?
                if !isConfidential {
                    for event in timelineEvents.reversed() {
                        guard let decoded = Self.decodeTimelineEvent(event),
                              decoded.type == "m.room.message",
                              !decoded.isRedactedUnsigned else { continue }
                        lastBody = decoded.body
                        lastSender = decoded.sender
                        lastTs = decoded.originServerTs
                        break
                    }
                }
                joinedSnapshots[roomId] = MatrixDirectRoomSnapshot(
                    roomId: roomId,
                    memberDisplayNames: memberDisplayNames,
                    memberAvatarUrls: memberAvatarUrls,
                    unreadCount: unreadCount,
                    lastMessageBody: lastBody,
                    lastMessageSender: lastSender,
                    lastMessageTimestampMs: lastTs,
                    isConfidential: isConfidential,
                    encryptionAlgorithm: encryptionAlgorithm
                )
            }
        }

        var pendingInvites: [PendingDirectInvite] = []
        if let inviteRooms = root["rooms"]?.object?["invite"]?.object {
            for (roomId, rawRoom) in inviteRooms {
                guard DirectConversations.isMatrixRoomId(roomId),
                      let events = rawRoom.object?["invite_state"]?.object?["events"]?.array else { continue }
                var ownInviteIsDirect = false
                var inviterUserId: String?
                var roomName: String?
                var namesByUserId: [String: String] = [:]
                for event in events {
                    guard let obj = event.object, let type = obj["type"]?.string else { continue }
                    let content = obj["content"]?.object
                    if type == "m.room.name", let name = content?["name"]?.string?.trimmingCharacters(in: .whitespacesAndNewlines),
                       !name.isEmpty {
                        roomName = name
                    } else if type == "m.room.member", let stateKey = obj["state_key"]?.string {
                        if let dn = content?["displayname"]?.string?.trimmingCharacters(in: .whitespacesAndNewlines),
                           !dn.isEmpty {
                            namesByUserId[stateKey] = dn
                        }
                        if stateKey == ownUserId,
                           content?["membership"]?.string == "invite",
                           case let .boolean(isDirect) = content?["is_direct"],
                           isDirect == true,
                           let sender = obj["sender"]?.string,
                           DirectConversations.isMatrixUserId(sender),
                           sender != ownUserId,
                           !DirectConversations.isServiceUserId(sender) {
                            ownInviteIsDirect = true
                            inviterUserId = sender
                        }
                    }
                }
                if ownInviteIsDirect, let inviter = inviterUserId {
                    let displayName = namesByUserId[inviter] ?? MatrixTimelineReducer.displayName(fromSender: inviter)
                    pendingInvites.append(PendingDirectInvite(
                        roomId: roomId,
                        inviterUserId: inviter,
                        inviterDisplayName: displayName,
                        roomName: roomName,
                        isDirect: true
                    ))
                }
            }
        }

        var leftRooms: Set<String> = []
        if let leaveObj = root["rooms"]?.object?["leave"]?.object {
            for roomId in leaveObj.keys where DirectConversations.isMatrixRoomId(roomId) {
                leftRooms.insert(roomId)
            }
        }

        return MatrixDirectSyncResult(
            nextBatch: nextBatch,
            directMap: parsedDirectMap,
            joinedRooms: joinedSnapshots,
            pendingInvites: pendingInvites.sorted { $0.roomId < $1.roomId },
            leftRoomIds: leftRooms
        )
    }

    private static func decodeDirectMap(_ root: [String: StrictJSONValue]) -> [String: [String]] {
        var raw: [String: [String]] = [:]
        for (userId, value) in root {
            guard let array = value.array else { continue }
            raw[userId] = array.compactMap(\.string)
        }
        return DirectConversations.sanitizeDirectMap(raw)
    }

    // MARK: - Internal Helpers

    private func putRoomEvent(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        eventType: String,
        transactionId: String,
        payloadObject: [String: Any]
    ) async throws(MatrixClientFailure) -> String {
        try requirePlaintextAllowed(origin: homeserverOrigin, roomId: roomId)
        guard let body = try? JSONSerialization.data(withJSONObject: payloadObject),
              body.count <= StrictJSON.byteLimit else {
            throw .payloadTooLarge
        }
        let encodedRoom = Self.percentEncodePathSegment(roomId)
        let encodedType = Self.percentEncodePathSegment(eventType)
        guard let url = URL(
            string: "\(homeserverOrigin)/_matrix/client/v3/rooms/\(encodedRoom)/send/\(encodedType)/\(transactionId)"
        ) else {
            throw .invalidInput
        }
        let root = try await matrixJSONRequest(
            url: url,
            method: "PUT",
            matrixAccessToken: matrixAccessToken,
            jsonBody: body
        )
        guard let eventId = root["event_id"]?.string, Self.isValidMatrixEventId(eventId) else {
            throw .protocolViolation
        }
        return eventId
    }

    private func matrixJSONRequest(
        url: URL,
        method: String,
        matrixAccessToken: String,
        jsonBody: Data?,
        responseByteLimit: Int = StrictJSON.byteLimit
    ) async throws(MatrixClientFailure) -> [String: StrictJSONValue] {
        try await performJSONRequest(url: url, method: method, bearerToken: matrixAccessToken, jsonBody: jsonBody, responseByteLimit: responseByteLimit)
    }

    private func matrixUnauthenticatedJSONRequest(
        url: URL,
        method: String,
        jsonBody: Data?
    ) async throws(MatrixClientFailure) -> [String: StrictJSONValue] {
        try await performJSONRequest(url: url, method: method, bearerToken: nil, jsonBody: jsonBody)
    }

    private func performJSONRequest(
        url: URL,
        method: String,
        bearerToken: String?,
        jsonBody: Data?,
        responseByteLimit: Int = StrictJSON.byteLimit
    ) async throws(MatrixClientFailure) -> [String: StrictJSONValue] {
        try fence.checkActive()
        var headers = [
            "Accept": "application/json",
            "Cache-Control": "no-store",
        ]
        if jsonBody != nil {
            headers["Content-Type"] = "application/json"
        }
        let result = await MatrixHTTPTransport(
            protocolClass: protocolClass,
            timeout: timeout,
            maxResponseBytes: responseByteLimit,
            fence: fence
        ).perform(
            url: url,
            method: method,
            bearerToken: bearerToken,
            headers: headers,
            body: jsonBody
        )
        try fence.checkActive()
        switch result {
        case .redirected, .tooLarge:
            throw .protocolViolation
        case let .failure(reason):
            throw .transport(reason)
        case let .response(status, body):
            switch status {
            case 200:
                guard let parsed = try? StrictJSON.parse(body, byteLimit: responseByteLimit),
                      let object = parsed.object else {
                    throw .protocolViolation
                }
                return object
            case 401:
                if Self.isDeletedDeviceResponse(body, byteLimit: responseByteLimit) { throw .deviceDeleted }
                throw .unauthorized
            case 403:
                throw .forbidden
            case 404:
                throw .notFound
            case 413:
                throw .payloadTooLarge
            case 429:
                throw .rateLimited
            case 500...599:
                throw .serviceUnavailable
            default:
                throw .protocolViolation
            }
        }
    }

    private func validateHomeserverOriginAndToken(
        homeserverOrigin: String,
        matrixAccessToken: String
    ) throws(MatrixClientFailure) {
        do {
            try IssuerAdmission.validateOrigin(homeserverOrigin, loopback: loopback)
        } catch {
            throw .invalidInput
        }
        guard !matrixAccessToken.isEmpty,
              matrixAccessToken.utf8.count <= 4096,
              matrixAccessToken.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E }) else {
            throw .invalidInput
        }
    }

    private func unwrapCoreReply(
        _ reply: CoreReply,
        expectedStatuses: Set<Int>
    ) throws(MatrixClientFailure) -> Data {
        switch reply {
        case let .answered(status, body):
            if expectedStatuses.contains(status) { return body }
            switch status {
            case 404: throw .notFound
            case 413: throw .payloadTooLarge
            case 429: throw .rateLimited
            case 500...599: throw .serviceUnavailable
            default: throw .protocolViolation
            }
        case .forbidden: throw .forbidden
        case .signedOut: throw .signedOut
        case .signedOutNotWiped: throw .signedOutNotWiped
        case .identityUnavailable: throw .identityUnavailable
        case .tooLarge: throw .payloadTooLarge
        case .pathRefused, .redirected: throw .protocolViolation
        case let .transport(reason): throw .transport(reason)
        }
    }

    private struct UploadTicket {
        let attachmentId: String
        let uploadURL: URL
        let headers: [String: String]
    }

    private static func decodeUploadTicket(
        _ data: Data,
        loopback: LoopbackPolicy
    ) throws(MatrixClientFailure) -> UploadTicket {
        guard let parsed = try? StrictJSON.parse(data, byteLimit: StrictJSON.byteLimit),
              let root = parsed.object,
              let attachmentId = root["attachmentId"]?.string,
              TrustPolicy.canonicalNonNilUUID(attachmentId),
              let rawURL = root["uploadUrl"]?.string,
              rawURL.utf8.count <= 2048,
              root["method"]?.string == "PUT",
              let rawHeaders = root["headers"]?.object,
              root["expiresAt"]?.string != nil,
              let url = URL(string: rawURL),
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
              components.user == nil,
              components.password == nil,
              components.fragment == nil,
              let host = components.host?.lowercased(),
              !host.isEmpty else {
            throw .protocolViolation
        }
        let scheme = components.scheme?.lowercased()
        let isLoopbackHost = (host == "localhost" || host == "127.0.0.1" || host == "::1")
        if scheme == "https" {
            // Permitted
        } else if scheme == "http" && loopback == .admitForDevelopment && isLoopbackHost {
            // Permitted only under explicit loopback policy
        } else {
            throw .protocolViolation
        }

        var validatedHeaders: [String: String] = [:]
        guard rawHeaders.count <= 16 else { throw .protocolViolation }
        for (name, val) in rawHeaders {
            let lower = name.lowercased()
            guard !name.isEmpty,
                  name.utf8.count <= 128,
                  !forbiddenPresignedHeaders.contains(lower),
                  !lower.hasPrefix("proxy-"),
                  !lower.hasPrefix("sec-"),
                  name.utf8.allSatisfy({ $0 >= 0x21 && $0 <= 0x7E && $0 != UInt8(ascii: ":") }),
                  let text = val.string,
                  text.utf8.count <= 1024,
                  !text.utf8.contains(0x0D),
                  !text.utf8.contains(0x0A) else {
                throw .protocolViolation
            }
            validatedHeaders[name] = text
        }
        return UploadTicket(attachmentId: attachmentId, uploadURL: url, headers: validatedHeaders)
    }

    private static func decodeCompletedAttachment(
        _ data: Data,
        expectedAttachmentId: String,
        expectedSha256: String,
        expectedSizeBytes: Int
    ) throws(MatrixClientFailure) -> AttachmentMetadataRef {
        guard let parsed = try? StrictJSON.parse(data, byteLimit: StrictJSON.byteLimit),
              let root = parsed.object,
              let id = root["id"]?.string,
              id == expectedAttachmentId,
              let filename = root["filename"]?.string,
              let rawMime = root["contentType"]?.string,
              let mime = AttachmentMimeType(rawValue: rawMime),
              let sizeInt64 = root["sizeBytes"]?.integer,
              Int(sizeInt64) == expectedSizeBytes,
              let sha256 = root["sha256"]?.string,
              sha256 == expectedSha256,
              let ref = try? AttachmentMetadataRef(
                  id: id,
                  filename: filename,
                  contentType: mime,
                  sizeBytes: expectedSizeBytes
              ) else {
            throw .protocolViolation
        }
        return ref
    }

    private static func isValidAttachmentStorageURL(_ url: URL, loopback: LoopbackPolicy) -> Bool {
        guard url.absoluteString.utf8.count <= 2048,
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
              components.user == nil,
              components.password == nil,
              components.fragment == nil,
              let host = components.host?.lowercased(),
              !host.isEmpty else {
            return false
        }
        let scheme = components.scheme?.lowercased()
        let isLoopbackHost = (host == "localhost" || host == "127.0.0.1" || host == "::1")
        if scheme == "https" {
            return true
        }
        return scheme == "http" && loopback == .admitForDevelopment && isLoopbackHost
    }

    private static func isLowercaseHex64(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard bytes.count == 64 else { return false }
        return bytes.allSatisfy { ($0 >= 48 && $0 <= 57) || ($0 >= 97 && $0 <= 102) }
    }

    private static func decodeDownloadResolution(
        _ data: Data,
        expectedAttachmentId: String,
        loopback: LoopbackPolicy
    ) throws(MatrixClientFailure) -> AttachmentDownloadResolution {
        guard let parsed = try? StrictJSON.parse(data, byteLimit: StrictJSON.byteLimit),
              let root = parsed.object,
              let id = root["id"]?.string,
              id == expectedAttachmentId,
              let filename = root["filename"]?.string,
              let rawMime = root["contentType"]?.string,
              let mime = AttachmentMimeType(rawValue: rawMime),
              let sizeInt64 = root["sizeBytes"]?.integer,
              let sizeBytes = Int(exactly: sizeInt64),
              (1...AttachmentMetadataRef.maxSizeBytes).contains(sizeBytes),
              let sha256 = root["sha256"]?.string,
              isLowercaseHex64(sha256),
              let rawURL = root["downloadUrl"]?.string,
              rawURL.utf8.count <= 2048,
              let url = URL(string: rawURL),
              isValidAttachmentStorageURL(url, loopback: loopback),
              let expiresAt = root["expiresAt"]?.string,
              !expiresAt.isEmpty,
              let disposition = root["disposition"]?.string,
              !disposition.isEmpty else {
            throw .protocolViolation
        }
        let cleanedFilename = AttachmentMetadataRef.cleanFilename(filename)
        guard !cleanedFilename.isEmpty else { throw .protocolViolation }
        return AttachmentDownloadResolution(
            id: id,
            filename: cleanedFilename,
            contentType: mime,
            sizeBytes: sizeBytes,
            sha256: sha256,
            downloadURL: url,
            expiresAt: expiresAt,
            disposition: disposition
        )
    }

    static func decodeTimelineEvent(_ value: StrictJSONValue) -> MatrixRawTimelineEvent? {
        guard let obj = value.object,
              let type = obj["type"]?.string,
              let eventId = obj["event_id"]?.string,
              isValidMatrixEventId(eventId),
              let sender = obj["sender"]?.string,
              (try? MatrixUserId(sender)) != nil,
              let originServerTs = obj["origin_server_ts"]?.integer else {
            return nil
        }
        let content = obj["content"]?.object
        let unsignedObj = obj["unsigned"]?.object
        let isRedactedUnsigned = (unsignedObj?["redacted_because"]?.object != nil)
        let transactionId = unsignedObj?["transaction_id"]?.string

        let msgtype = content?["msgtype"]?.string
        let body = content?["body"]?.string
        let newContentBody = content?["m.new_content"]?.object?["body"]?.string

        let relates = content?["m.relates_to"]?.object
        let relationType = relates?["rel_type"]?.string
        let relatesToEventId = relates?["event_id"]?.string
        let reactionKey = relates?["key"]?.string
        let replyToEventId = relates?["m.in_reply_to"]?.object?["event_id"]?.string
        let redactsEventId = obj["redacts"]?.string ?? content?["redacts"]?.string

        var attachments: [AttachmentMetadataRef] = []
        if let rawRefs = content?[AttachmentMetadataRef.matrixFieldName]?.array {
            for item in rawRefs.prefix(AttachmentMetadataRef.maxRefsPerMessage) {
                guard let refObj = item.object,
                      let id = refObj["id"]?.string,
                      let filename = refObj["filename"]?.string,
                      let rawMime = refObj["contentType"]?.string,
                      let mime = AttachmentMimeType(rawValue: rawMime),
                      let size64 = refObj["sizeBytes"]?.integer,
                      let size = Int(exactly: size64),
                      let validated = try? AttachmentMetadataRef(
                          id: id,
                          filename: filename,
                          contentType: mime,
                          sizeBytes: size
                      ) else {
                    continue
                }
                attachments.append(validated)
            }
        }

        return MatrixRawTimelineEvent(
            type: type,
            eventId: eventId,
            sender: sender,
            originServerTs: originServerTs,
            msgtype: msgtype,
            body: body,
            newContentBody: newContentBody,
            relationType: relationType,
            relatesToEventId: relatesToEventId,
            reactionKey: reactionKey,
            replyToEventId: replyToEventId,
            redactsEventId: redactsEventId,
            transactionId: transactionId,
            isRedactedUnsigned: isRedactedUnsigned,
            attachments: attachments,
            callId: content?["call_id"]?.string,
            callPartyId: content?["party_id"]?.string,
            encryptionAlgorithm: (type == "m.room.encryption" || type == "m.room.encrypted")
                ? content?["algorithm"]?.string
                : nil
        )
    }

    static func isValidMatrixEventId(_ value: String) -> Bool {
        value.hasPrefix("$")
            && (2...255).contains(value.utf8.count)
            && value.utf8.allSatisfy { $0 >= 0x21 && $0 <= 0x7E }
    }

    static func isValidDNSLabel(_ slug: String) -> Bool {
        let bytes = Array(slug.lowercased().utf8)
        guard (1...63).contains(bytes.count),
              bytes.first != UInt8(ascii: "-"),
              bytes.last != UInt8(ascii: "-") else {
            return false
        }
        return bytes.allSatisfy {
            ($0 >= UInt8(ascii: "a") && $0 <= UInt8(ascii: "z"))
                || ($0 >= UInt8(ascii: "0") && $0 <= UInt8(ascii: "9"))
                || $0 == UInt8(ascii: "-")
        }
    }

    static func sha256LowercaseHex(_ data: Data) -> String {
        let digest = SHA256.hash(data: data)
        return KoderaMobileFfiBridge.encodeHex(Data(digest))
    }

    private static func isValidSsoState(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard (16...128).contains(bytes.count) else { return false }
        return bytes.allSatisfy { b in
            (b >= 0x30 && b <= 0x39)
                || (b >= 0x41 && b <= 0x5A)
                || (b >= 0x61 && b <= 0x7A)
                || b == 0x2D || b == 0x5F
        }
    }

    private static func isValidExpectedOidcSubject(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard (1...255).contains(bytes.count) else { return false }
        return bytes.allSatisfy { $0 >= 0x21 && $0 <= 0x7E && $0 != UInt8(ascii: ":") }
    }

    private static func constantTimeEquals(_ lhs: String, _ rhs: String) -> Bool {
        let a = Array(lhs.utf8)
        let b = Array(rhs.utf8)
        let maxLen = max(a.count, b.count)
        var diff = a.count ^ b.count
        for i in 0..<maxLen {
            let x = i < a.count ? Int(a[i]) : 0
            let y = i < b.count ? Int(b[i]) : 0
            diff |= (x ^ y)
        }
        return diff == 0
    }

    private static func percentEncodePathSegment(_ value: String) -> String {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._~")
        return value.addingPercentEncoding(withAllowedCharacters: allowed) ?? value
    }

    private static func percentEncodeQueryComponent(_ value: String) -> String {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._~")
        return value.addingPercentEncoding(withAllowedCharacters: allowed) ?? value
    }
}

/// Seals a session in the vault: organisation, vault device ID, the session's bytes, whether the admission it
/// was issued under still holds, and what to do once it is written. The vault asks `admissionHolds` under its
/// own lock, on entry and right before it writes, and stores nothing once it is `false`; it runs `onSaved`
/// under that same lock right after the write, so whatever `onSaved` records (an ended account's recovery)
/// is in place before any other seal or removal can run. Returns whether the session was stored.
/// Reads the stored session of an organisation and vault device ID: `nil` only when none is stored. A vault
/// that could not be read throws (`.serviceUnavailable`, or `.signedOut` once the caller's session ended), so
/// only the operation that met the failure stops, and nothing is exchanged over a row that could not be read.
public typealias MatrixSessionVaultLoad = @Sendable (
    _ organisationId: String, _ vaultDeviceId: String
) throws(MatrixClientFailure) -> Data?

public typealias MatrixSessionVaultSave = @Sendable (
    _ organisationId: String, _ vaultDeviceId: String, _ data: Data, _ admissionHolds: () -> Bool,
    _ onSaved: () -> Void
) throws(MatrixClientFailure) -> Bool

/// Live `ChannelConversationTransport` backed by `MatrixRoomClient`, supporting both pre-authenticated
/// tokens and production Synapse OIDC SSO (`m.login.token`) sessions sealed in `KeychainSessionVault`.
public actor MatrixChannelConversationTransport: ChannelConversationTransport {
    private final class UserIdBox: @unchecked Sendable {
        private let lock = NSLock()
        private var current: String
        init(_ initial: String) { self.current = initial }
        var value: String {
            get { lock.withLock { current } }
            set { lock.withLock { current = newValue } }
        }
    }

    private enum AuthStrategy: Sendable {
        case staticToken(accessToken: String)
        case ssoVault(
            organisationId: String,
            vaultDeviceId: String,
            expectedSubjectProvider: @Sendable () async throws(MatrixClientFailure) -> String,
            ssoAuthorizer: MatrixSsoAuthorizer,
            loadVault: MatrixSessionVaultLoad,
            saveVault: MatrixSessionVaultSave,
            onSessionEstablished: (@Sendable (PersistedMatrixSession) -> Void)?
        )
    }

    /// `nil` keeps today's path: no exchange is ever attempted.
    private let sessionExchanger: MatrixSessionExchanger?
    /// Whether the interactive sign-in may stand in for an unavailable exchange on this platform.
    private let interactiveFallbackAvailable: Bool
    /// The workspace homeserver's slug, resolved once before the first authenticated operation (the newest
    /// tenant's slug, SRV-ADR-0023). `nil`: the organisation slug given at init names the homeserver.
    private let homeserverSlug: (@Sendable () async throws(MatrixClientFailure) -> String)?
    private var homeserverResolved: Bool
    /// Removes this homeserver account's stored session and pushers (and nothing else) when its access ended.
    /// Returns whether the removal succeeded (nothing stored counts as success); a failure is never ignored:
    /// the account stays blocked until a later removal succeeds (`admitAccount`).
    /// Returns the generation the `403` was recorded at, assigned under the record's lock (`nil` when nothing
    /// was recorded), which `onAccessEnded` is given as is.
    private let forgetVault: (@Sendable (String, String) -> UInt64?)?
    /// Asked before anything is restored, synced or exchanged for this homeserver account (`memberTapped`):
    /// `nil` while its access ended, so nothing is sent. The app backs it with `MatrixAccessEndedAccounts`.
    private let admitAccount: (@Sendable (_ memberTapped: Bool) -> MatrixAccountAdmission?)?
    /// Whether an admission still holds: no `403` was recorded for this account since. Asked right before and
    /// right after a session is stored; a session whose admission no longer holds is never kept.
    private let admissionCurrent: (@Sendable (MatrixAccountAdmission) -> Bool)?
    /// Told after this homeserver ended the member's access, once this transport dropped its own copy, with
    /// the exact generation `forgetVault` recorded that `403` at (never read again afterwards: a sibling's
    /// recovery may have moved the account on by then).
    private let onAccessEnded: (@Sendable (_ endedGeneration: UInt64?) -> Void)?
    /// Told once a newly issued session for this account was stored, with the admission it was issued under:
    /// an ended account is admitted again only for a tapped admission that still holds. Returns the admission
    /// the session holds under after the recovery (a new generation), `nil` when nothing recovered.
    private let onAccountRecovered: (@Sendable (MatrixAccountAdmission, _ deviceId: String) -> MatrixAccountAdmission?)?
    /// Removes the row a store wrote and then found unkept, given the admission it was stored under: only
    /// while the account is ended, or still clear at that admission's generation with the persisted record
    /// unconfirmed. Never past a recovery or a newer `403`. Returns whether a row was removed.
    /// The access token is the unkept row's own: a sibling's row stored since is never removed.
    private let forgetEndedVault: (@Sendable (String, String, MatrixAccountAdmission?, _ accessToken: String) -> Bool)?
    /// Whether a session issued under an admission, for the given device (and access token, when known), lost
    /// to a sibling's session on that same device (a recovery, or a store at the same generation with another
    /// token): that losing session is dropped without a logout, which would end the sibling's device too.
    private let recoverySuperseded: (@Sendable (MatrixAccountAdmission, _ deviceId: String, _ accessToken: String?) -> Bool)?
    /// Reserves the logout of a losing session's device, as one step with the `recoverySuperseded` question:
    /// `nil` when no logout may run (a sibling's session on that device owns the account, or that device's
    /// logout is already in flight). While the lease is held no session is stored onto that device; it is
    /// finished once the logout is over. Preferred over `recoverySuperseded` when given. A `nil` device (a
    /// malformed answer's) reserves every device of the account.
    private let beginDeviceLogout: (@Sendable (MatrixAccountAdmission?, _ deviceId: String?, _ accessToken: String)
        -> MatrixDeviceLogoutLease?)?
    /// Asked under the vault lock, right before a session issued under an admission is written onto its
    /// device: `false` while that device's logout is in flight, or once one finished after the admission was
    /// taken (it may have revoked the session before it arrived). Nothing is stored then.
    private let canStoreOnDevice: (@Sendable (MatrixAccountAdmission, _ deviceId: String) -> Bool)?
    /// Once a store's vault lock is released, whether its writer keeps the row it stored under an admission
    /// with that access token (the admission still holds); clears the row's unkept mark in the same step.
    private let confirmStored: (@Sendable (MatrixAccountAdmission, _ accessToken: String) -> Bool)?
    /// Whether a row read from the vault, by its access token, is one its writer has not kept yet: it is
    /// never restored.
    private let restoredSessionUnkept: (@Sendable (_ accessToken: String) -> Bool)?
    /// Marks the row stored with an access token as one its writer will not keep (a tapped recovery that
    /// lost): no reader restores it, before or after its cleanup.
    private let markUnkept: (@Sendable (_ accessToken: String) -> Void)?
    /// Run by the vault under its lock, right after a write (in `onSaved`): records the stored session's slot
    /// (organisation and vault device ID), its Matrix device and access token, and tries the recovery the
    /// write asks for (a tapped try's admission), as one step. A row whose ended account did not recover is
    /// marked unkept in that same step. Returns the recovered admission. Without it, `onSaved` asks
    /// `onAccountRecovered` alone, and the vault records the stored session itself.
    private let recordStored: (@Sendable (_ organisationId: String, _ vaultDeviceId: String, _ deviceId: String,
                                          _ accessToken: String, _ recovering: MatrixAccountAdmission?)
        -> MatrixAccountAdmission?)?
    /// Admits a sign-in sheet under an admission and registers its lease to be cancelled, in one step.
    private let beginPresentation: (@Sendable (MatrixAccountAdmission, MatrixSsoPresentationLease) -> Bool)?
    /// The session this transport belongs to: an issued session is never stored once it ended.
    private let sessionFence: SessionFence?
    private let authorityEpoch: (@Sendable () -> UInt64)?
    private var lastAuthorityEpoch: UInt64?
    private let prepareSession: (@Sendable (PersistedMatrixSession) async throws(MatrixClientFailure) -> Void)?
    private let revalidateRecovery: (@Sendable (PersistedMatrixSession) async throws(MatrixClientFailure) -> Bool)?


    private let userIdBox: UserIdBox
    public nonisolated var ownUserId: String { userIdBox.value }
    private let fetchWorkspace: (@Sendable (String) async -> WorkspaceOutcome)?
    private let roomClient: MatrixRoomClient
    private var organisationSlug: String
    private let matrixDomain: String
    private var matrixServerName: String
    private let authStrategy: AuthStrategy
    /// Coalescing key for 401 auth recovery: strictly `(account, homeserver, expiredAccessToken)`
    /// regardless of caller prompt/fallback flags so concurrent callers never double-spend a refresh token.
    private struct AuthRecoveryKey: Hashable, Sendable {
        let account: String
        let homeserver: String
        let failedToken: String
    }

    private var cachedHomeserverOrigin: String?
    private var cachedSession: PersistedMatrixSession?
    private var voiceRefreshTask: Task<RoomAccessRenewalOutcome, Never>?
    private var inFlightDirectCreations: [String: Task<String, Error>] = [:]
    /// Pending newly-created DM rooms keyed by sorted participants until `history_visibility` + `m.direct` succeed.
    private var pendingDirectRooms: [String: String] = [:]
    private var inFlightAuthRecoveries: [AuthRecoveryKey: Task<(PersistedMatrixSession, MatrixAccountAdmission?), Error>] = [:]
    /// The account generation `cachedSession` was stored or restored under (`nil` without an account gate): a
    /// cached session is reused only while the account is still at it and was not ended since.
    private var cachedSessionGeneration: UInt64?

    public init(
        ownUserId: String,
        roomClient: MatrixRoomClient,
        organisationSlug: String,
        matrixDomain: String,
        matrixServerName: String,
        matrixAccessToken: String,
        fetchWorkspace: (@Sendable (String) async -> WorkspaceOutcome)? = nil
    ) {
        self.userIdBox = UserIdBox(ownUserId)
        self.roomClient = roomClient
        self.fetchWorkspace = fetchWorkspace
        self.organisationSlug = organisationSlug
        self.matrixDomain = matrixDomain
        self.matrixServerName = matrixServerName
        self.authStrategy = .staticToken(accessToken: matrixAccessToken)
        self.sessionExchanger = nil
        self.interactiveFallbackAvailable = true
        self.homeserverSlug = nil
        self.homeserverResolved = true
        self.forgetVault = nil
        self.admitAccount = nil
        self.admissionCurrent = nil
        self.onAccessEnded = nil
        self.onAccountRecovered = nil
        self.forgetEndedVault = nil
        self.recoverySuperseded = nil
        self.beginDeviceLogout = nil
        self.canStoreOnDevice = nil
        self.confirmStored = nil
        self.restoredSessionUnkept = nil
        self.markUnkept = nil
        self.recordStored = nil
        self.beginPresentation = nil
        self.sessionFence = nil
        self.authorityEpoch = nil
        self.prepareSession = nil
        self.revalidateRecovery = nil
    }

    public init(
        roomClient: MatrixRoomClient,
        organisationId: String,
        organisationSlug: String,
        matrixDomain: String,
        vaultDeviceId: String,
        initialExpectedSubject: String? = nil,
        expectedSubjectProvider: @escaping @Sendable () async throws(MatrixClientFailure) -> String,
        ssoAuthorizer: @escaping MatrixSsoAuthorizer,
        loadVault: @escaping MatrixSessionVaultLoad,
        saveVault: @escaping MatrixSessionVaultSave,
        onSessionEstablished: (@Sendable (PersistedMatrixSession) -> Void)? = nil,
        fetchWorkspace: (@Sendable (String) async -> WorkspaceOutcome)? = nil,
        sessionExchanger: MatrixSessionExchanger? = nil,
        interactiveFallbackAvailable: Bool = true,
        homeserverSlug: (@Sendable () async throws(MatrixClientFailure) -> String)? = nil,
        forgetVault: (@Sendable (String, String) -> UInt64?)? = nil,
        admitAccount: (@Sendable (_ memberTapped: Bool) -> MatrixAccountAdmission?)? = nil,
        admissionCurrent: (@Sendable (MatrixAccountAdmission) -> Bool)? = nil,
        onAccessEnded: (@Sendable (_ endedGeneration: UInt64?) -> Void)? = nil,
        onAccountRecovered: (@Sendable (MatrixAccountAdmission, _ deviceId: String) -> MatrixAccountAdmission?)? = nil,
        forgetEndedVault: (@Sendable (String, String, MatrixAccountAdmission?, _ accessToken: String) -> Bool)? = nil,
        recoverySuperseded: (@Sendable (MatrixAccountAdmission, _ deviceId: String, _ accessToken: String?) -> Bool)? = nil,
        beginDeviceLogout: (@Sendable (MatrixAccountAdmission?, _ deviceId: String?, _ accessToken: String)
            -> MatrixDeviceLogoutLease?)? = nil,
        canStoreOnDevice: (@Sendable (MatrixAccountAdmission, _ deviceId: String) -> Bool)? = nil,
        confirmStored: (@Sendable (MatrixAccountAdmission, _ accessToken: String) -> Bool)? = nil,
        restoredSessionUnkept: (@Sendable (_ accessToken: String) -> Bool)? = nil,
        markUnkept: (@Sendable (_ accessToken: String) -> Void)? = nil,
        recordStored: (@Sendable (_ organisationId: String, _ vaultDeviceId: String, _ deviceId: String,
                                  _ accessToken: String, _ recovering: MatrixAccountAdmission?)
            -> MatrixAccountAdmission?)? = nil,
        beginPresentation: (@Sendable (MatrixAccountAdmission, MatrixSsoPresentationLease) -> Bool)? = nil,
        sessionFence: SessionFence? = nil,
        authorityEpoch: (@Sendable () -> UInt64)? = nil,
        prepareSession: (@Sendable (PersistedMatrixSession) async throws(MatrixClientFailure) -> Void)? = nil,
        revalidateRecovery: (@Sendable (PersistedMatrixSession) async throws(MatrixClientFailure) -> Bool)? = nil
    ) {
        self.sessionExchanger = sessionExchanger
        self.interactiveFallbackAvailable = interactiveFallbackAvailable
        self.homeserverSlug = homeserverSlug
        // A switch, not `== nil`: comparing a typed-throws function type needs newer runtime support.
        if case .some = homeserverSlug { self.homeserverResolved = false } else { self.homeserverResolved = true }
        self.forgetVault = forgetVault
        self.admitAccount = admitAccount
        self.admissionCurrent = admissionCurrent
        self.onAccessEnded = onAccessEnded
        self.onAccountRecovered = onAccountRecovered
        self.forgetEndedVault = forgetEndedVault
        self.recoverySuperseded = recoverySuperseded
        self.beginDeviceLogout = beginDeviceLogout
        self.canStoreOnDevice = canStoreOnDevice
        self.confirmStored = confirmStored
        self.restoredSessionUnkept = restoredSessionUnkept
        self.markUnkept = markUnkept
        self.recordStored = recordStored
        self.beginPresentation = beginPresentation
        self.sessionFence = sessionFence
        self.authorityEpoch = authorityEpoch
        self.prepareSession = prepareSession
        self.revalidateRecovery = revalidateRecovery
        let serverName = "\(organisationSlug.lowercased()).\(matrixDomain.lowercased())"
        let initialUser = "@\(initialExpectedSubject ?? "member"):\(serverName)"
        self.userIdBox = UserIdBox(initialUser)
        self.roomClient = roomClient
        self.fetchWorkspace = fetchWorkspace
        self.organisationSlug = organisationSlug.lowercased()
        self.matrixDomain = matrixDomain.lowercased()
        self.matrixServerName = serverName
        self.authStrategy = .ssoVault(
            organisationId: organisationId,
            vaultDeviceId: vaultDeviceId,
            expectedSubjectProvider: expectedSubjectProvider,
            ssoAuthorizer: ssoAuthorizer,
            loadVault: loadVault,
            saveVault: saveVault,
            onSessionEstablished: onSessionEstablished
        )
    }

    /// The homeserver this transport talks to, once resolved: `{slug}.{matrix domain}`.
    public var serverName: String { matrixServerName }

    public func logoutIfAuthenticated() async {
        guard let session = cachedSession else { return }
        cachedSession = nil
        cachedSessionGeneration = nil
        await roomClient.logout(homeserverOrigin: session.homeserverOrigin, matrixAccessToken: session.accessToken)
    }

    /// Drops the in-memory session without a logout: another transport learned that this homeserver ended the
    /// member's access, or replaced the stored session.
    public func forgetCachedSession() {
        dropCachedSession()
    }

    /// Drops the in-memory session only when it is the given account's (its homeserver and Matrix user): a late
    /// `403` for one organisation never touches another organisation's session. Returns whether it was dropped.
    /// With `generationAtMost`, a session cached under a newer account generation (a recovery committed after
    /// that `403`) is kept: a late cleanup never drops the session that replaced the ended one.
    @discardableResult
    public func forgetCachedSession(matchingServerName serverName: String, userId: String,
                                    generationAtMost: UInt64? = nil) -> Bool {
        guard let cachedSession, cachedSession.serverName == serverName, cachedSession.userId == userId else {
            return false
        }
        if let generationAtMost, let cachedSessionGeneration, cachedSessionGeneration > generationAtMost {
            return false
        }
        dropCachedSession()
        return true
    }

    private func dropCachedSession() {
        cachedSession = nil
        cachedHomeserverOrigin = nil
        cachedSessionGeneration = nil
        pendingDirectRooms.removeAll()
    }

    private func cache(_ session: PersistedMatrixSession, admission: MatrixAccountAdmission?) {
        cachedSession = session
        cachedHomeserverOrigin = session.homeserverOrigin
        cachedSessionGeneration = admission?.generation
        userIdBox.value = session.userId
    }

    /// The active workspace's first sync, before any room opens (SRV-ADR-0027 "At app start"). Restores or
    /// exchanges the session and never opens the sign-in sheet. Returns `next_batch`.
    public func syncWorkspace(
        renew: (@Sendable (PersistedMatrixSession) throws(MatrixClientFailure) -> Bool)? = nil,
        existingOnly: Bool = false
    ) async throws(MatrixClientFailure) -> String {
        try await withAuthenticatedRetry(allowsSignInPrompt: false, prepareRestored: true,
                                         renew: renew, existingOnly: existingOnly) { origin, token, _, _ in
            try await roomClient.syncAccount(homeserverOrigin: origin, matrixAccessToken: token)
        }
    }

    private func resolveHomeserver() async throws(MatrixClientFailure) {
        guard !homeserverResolved, let homeserverSlug else { return }
        let slug = try await homeserverSlug().lowercased()
        guard !homeserverResolved else { return }
        guard MatrixRoomClient.isValidDNSLabel(slug) else { throw .invalidInput }
        organisationSlug = slug
        matrixServerName = "\(slug).\(matrixDomain)"
        let subject = userIdBox.value.dropFirst().split(separator: ":", maxSplits: 1).first.map(String.init) ?? "member"
        userIdBox.value = "@\(subject):\(matrixServerName)"
        homeserverResolved = true
    }

    /// An issued session that will not be kept (its storage failed or was refused, or the attempt was
    /// abandoned) is logged out while the origin is still authorized. The logout runs detached, so a cancelled
    /// caller cannot skip it.
    private func dispose(_ session: PersistedMatrixSession, expectedEpoch: UInt64?) async {
        let client = roomClient
        let epochCheck = authorityEpoch
        let stillAuthorized: (@Sendable () -> Bool)? = expectedEpoch.flatMap { expected in
            epochCheck.map { check in { @Sendable in check() == expected } }
        }
        await Task.detached {
            if let stillAuthorized, !stillAuthorized() { return }
            await client.logout(homeserverOrigin: session.homeserverOrigin, matrixAccessToken: session.accessToken,
                                shouldLogout: stillAuthorized)
        }.value
    }

    /// Stores a session while authority holds. A refused store logs it out while authority still holds. With the
    /// exchange wired, a newly `issued` session (exchanged, or the interactive fallback's login) is also logged
    /// out when the caller gave up first or the vault failed (it threw): nothing it issued is left untracked.
    /// A refresh rotation, and every session while no exchange is wired, keeps today's path: a failed store
    /// throws without a logout, so a transient Keychain error never ends an existing device. A session whose
    /// `admission` no longer holds (another transport heard a `403` meanwhile, checked again under the vault
    /// lock) is never kept: it is logged out and the call ends as `.accessEnded`. Returns the admission the
    /// stored session holds under: the recovered one when an ended account recovered, else `admission`.
    private func store(
        _ session: PersistedMatrixSession,
        issued: Bool,
        admission: MatrixAccountAdmission?,
        organisationId: String,
        vaultDeviceId: String,
        saveVault: MatrixSessionVaultSave,
        expectedEpoch: UInt64? = nil
    ) async throws(MatrixClientFailure) -> MatrixAccountAdmission? {
        try ensureAuthorityHolds(expectedEpoch)
        // A switch, not `!= nil`: comparing a typed-throws function type needs newer runtime support.
        let exchangeIssued: Bool
        if issued, case .some = sessionExchanger { exchangeIssued = true } else { exchangeIssued = false }
        // The caller gave up (channel closed, app backgrounded) or the session ended after issuance. Skip the
        // write and discard the session while authority still holds.
        if exchangeIssued, Task.isCancelled || sessionFence?.isInvalidated == true {
            // Unless a sibling's recovery of the same device superseded it: that logout would end the sibling.
            await discard(session, admission: admission, expectedEpoch: expectedEpoch)
            throw .signedOut
        }
        if !admissionHolds(admission) {
            await discard(session, admission: admission, expectedEpoch: expectedEpoch)
            throw .accessEnded
        }
        let saved: Bool
        // The recovery of an ended account is committed in the same vault lock as the write: a sibling's
        // tapped recovery waiting for that lock then sees this one's newer generation and writes nothing.
        let recover = issued ? onAccountRecovered : nil
        var committed: MatrixAccountAdmission?
        do {
            let gate = admissionCurrent
            let deviceGate = canStoreOnDevice
            let record = recordStored
            let epochCheck = authorityEpoch
            saved = try saveVault(organisationId, vaultDeviceId, try session.encodeVaultData(), {
                // Under the vault lock, recheck the origin and the device before writing.
                if let expectedEpoch, let epochCheck, epochCheck() != expectedEpoch { return false }
                if let deviceGate, let admission, !deviceGate(admission, session.deviceId) { return false }
                guard let admission, let gate else { return true }
                return gate(admission)
            }, {
                if let record {
                    // The recovery, the slot's record and (when the recovery did not commit) the unkept mark,
                    // as one step: nothing can repair the record in between.
                    committed = record(organisationId, vaultDeviceId, session.deviceId, session.accessToken,
                                       issued ? admission : nil)
                    return
                }
                guard let admission, let recover else { return }
                committed = recover(admission, session.deviceId)
            })
        } catch {
            // The vault lock is released by now: a sibling's recovery of the same device may own it.
            try ensureAuthorityHolds(expectedEpoch)
            if exchangeIssued { await discard(session, admission: admission, expectedEpoch: expectedEpoch) }
            throw error
        }
        guard saved else {
            // The vault declined the write under its lock. Check which gate stopped it.
            try ensureAuthorityHolds(expectedEpoch)
            let ended = !admissionHolds(admission)
            await discard(session, admission: admission, expectedEpoch: expectedEpoch)
            throw ended ? .accessEnded : .signedOut
        }
        if let committed {
            // Again once the vault lock is released: a `403`, or a failed marker write that a relaunch could
            // lose, may have landed between the recovery and here. A refused row is marked unkept in the same
            // step, so no reader restores it before its cleanup.
            guard keptAfterWrite(committed, accessToken: session.accessToken) else {
                try await unkept(session, admission: committed, organisationId: organisationId,
                                 vaultDeviceId: vaultDeviceId, expectedEpoch: expectedEpoch)
                throw .accessEnded
            }
            return committed
        }
        if issued, let admission, admission.wasEnded, let recover {
            // A tapped try on an ended account whose recovery did not commit under the vault lock (a vault that
            // does not run `onSaved`, or a marker write that failed then). The recovery is asked first: a
            // confirmation before it would clear the row's unkept mark, and a recovery that then loses (a `403`,
            // or a sibling's tapped recovery, maybe in another organisation's slot) would leave the row
            // restorable.
            if let recovered = recover(admission, session.deviceId) {
                guard keptAfterWrite(recovered, accessToken: session.accessToken) else {
                    try await unkept(session, admission: recovered, organisationId: organisationId,
                                     vaultDeviceId: vaultDeviceId, expectedEpoch: expectedEpoch)
                    throw .accessEnded
                }
                return recovered
            }
            // It lost: the row stays marked unkept, and goes only where it is still this write's to remove; the
            // logout is reserved through the device's lease, so a sibling's session on that device that owns
            // the account now is never logged out.
            markUnkept?(session.accessToken)
            try await unkept(session, admission: admission, organisationId: organisationId,
                             vaultDeviceId: vaultDeviceId, expectedEpoch: expectedEpoch)
            throw .accessEnded
        }
        if !keptAfterWrite(admission, accessToken: session.accessToken) {
            // The account moved on after the write (a vault that commits nothing under its lock can let a
            // `403`'s removal run before it), or the persisted record became unconfirmed. This call's session is
            // never used, and its row goes unless a pending removal or a sibling's recovery owns that slot now.
            try await unkept(session, admission: admission, organisationId: organisationId,
                             vaultDeviceId: vaultDeviceId, expectedEpoch: expectedEpoch)
            throw .accessEnded
        }
        guard issued, let admission, let recover else { return admission }
        // A vault that does not run `onSaved`: the recovery is recorded now.
        return recover(admission, session.deviceId) ?? admission
    }

    /// A session issued under `admission` that will not be kept: it is dropped and logged out, unless a
    /// sibling's recovery of the same device superseded it (a logout would end the sibling's session too).
    /// Whether this transport's channel closed does not matter here: the sibling's session is the account's.
    /// After a sign-out `recoverySuperseded` answers `false` and the logout runs: the sibling's session is being
    /// wiped as well. A losing session on another device is always logged out.
    /// With `beginDeviceLogout`, the question and the device's reservation are one step: a sibling that stores
    /// onto that device after it waits until the logout is over (its store is refused), and one that stored
    /// before it is seen here, so the logout never ends a session that was kept.
    private func discard(_ session: PersistedMatrixSession, admission: MatrixAccountAdmission?,
                         expectedEpoch: UInt64? = nil) async {
        dropCachedSession()
        guard authorityHolds(expectedEpoch) else { return }
        if let beginDeviceLogout {
            guard let lease = beginDeviceLogout(admission, session.deviceId, session.accessToken) else { return }
            await dispose(session, expectedEpoch: expectedEpoch)
            lease.finish()
            return
        }
        if let admission, let recoverySuperseded, recoverySuperseded(admission, session.deviceId, session.accessToken) {
            return
        }
        await dispose(session, expectedEpoch: expectedEpoch)
    }

    /// Whether the writer keeps the row it just stored under `admission`: the admission still holds once the
    /// vault lock is released, and the row's unkept mark (stored while the record was unconfirmed) goes with
    /// that answer, in one step.
    private func keptAfterWrite(_ admission: MatrixAccountAdmission?, accessToken: String) -> Bool {
        guard let admission, let confirmStored else { return admissionHolds(admission) }
        return confirmStored(admission, accessToken)
    }

    /// A session written under `admission` and then found unkept: its row is removed where that is still
    /// this write's to remove (`forgetEndedVault`), then the session is discarded.
    private func unkept(_ session: PersistedMatrixSession, admission: MatrixAccountAdmission?,
                        organisationId: String, vaultDeviceId: String,
                        expectedEpoch: UInt64? = nil) async throws(MatrixClientFailure) {
        dropCachedSession()
        _ = forgetEndedVault?(organisationId, vaultDeviceId, admission, session.accessToken)
        await discard(session, admission: admission, expectedEpoch: expectedEpoch)
        try ensureAuthorityHolds(expectedEpoch)
    }

    /// Right before a bearer leaves, for every request of an operation that sends several: a sibling's `403`
    /// (or a marker write a relaunch could lose) recorded since `admission` stops the rest, and the cached
    /// session goes.
    private func ensureAdmissionHolds(_ admission: MatrixAccountAdmission?) throws(MatrixClientFailure) {
        guard admissionHolds(admission) else {
            dropCachedSession()
            throw .accessEnded
        }
    }

    private func authorityHolds(_ expectedEpoch: UInt64?) -> Bool {
        guard let expectedEpoch, let authorityEpoch else { return true }
        return authorityEpoch() == expectedEpoch
    }

    private func ensureAuthorityHolds(_ expectedEpoch: UInt64?) throws(MatrixClientFailure) {
        guard authorityHolds(expectedEpoch) else {
            dropCachedSession()
            throw .serviceUnavailable
        }
    }

    /// The interactive fallback checks authority and admission before presenting the sheet and again before
    /// sending `/login`.
    private func ssoLogin(homeserverOrigin: String, expectedSubject: String, vaultDeviceId: String,
                          ssoAuthorizer: MatrixSsoAuthorizer,
                          admission: MatrixAccountAdmission?,
                          expectedEpoch: UInt64? = nil) async throws(MatrixClientFailure) -> PersistedMatrixSession {
        try ensureAuthorityHolds(expectedEpoch)
        try ensureAdmissionHolds(admission)
        let current = admissionCurrent
        let epochCheck = authorityEpoch
        let originAuthorized: (@Sendable () -> Bool)? = expectedEpoch.flatMap { expected in
            epochCheck.map { check in { @Sendable in check() == expected } }
        }
        let holds: (@Sendable () throws(MatrixClientFailure) -> Void)? = { () throws(MatrixClientFailure) in
            if let expectedEpoch, let epochCheck, epochCheck() != expectedEpoch { throw .serviceUnavailable }
            guard let admission, let current else { return }
            guard current(admission) else { throw .accessEnded }
        }
        // Where the authorizer presents: the admission's check and the sheet's registration in one step, so a
        // `403` recorded after it (on any thread) cancels the sheet, whether or not it has started.
        let gate = beginPresentation
        let admit: (@Sendable (MatrixSsoPresentationLease) -> MatrixClientFailure?)? = { lease in
            guard let admission, let gate else { return nil }
            return gate(admission, lease) ? nil : .accessEnded
        }
        do {
            // Checked right before the sheet is presented (after the hop into the room client, and again where
            // the authorizer presents) and once it returns, before `/login`.
            return try await roomClient.authenticateWithSso(
                homeserverOrigin: homeserverOrigin, serverName: matrixServerName, deviceId: vaultDeviceId,
                expectedSubject: expectedSubject, ssoAuthorizer: ssoAuthorizer, beforePresent: holds,
                beginPresentation: admit, beforeLogin: holds, shouldLogout: originAuthorized)
        } catch {
            if error == .accessEnded || error == .serviceUnavailable { dropCachedSession() }
            throw error
        }
    }

    private func admissionHolds(_ admission: MatrixAccountAdmission?) -> Bool {
        guard let admission, let admissionCurrent else { return true }
        return admissionCurrent(admission)
    }

    /// Access to this homeserver ended (or its removal is pending): nothing cached or stored is used and
    /// nothing is sent, until its removal succeeded and the member asks again.
    /// Returns the admission (`nil` without an account gate), to be checked again before a session is kept.
    @discardableResult
    private func checkAdmitted(_ armed: Bool) throws(MatrixClientFailure) -> MatrixAccountAdmission? {
        guard let admitAccount else { return nil }
        if let admission = admitAccount(armed) { return admission }
        dropCachedSession()
        throw .accessEnded
    }

    private func resolveAuthenticatedContext(
        allowsSignInPrompt: Bool = true,
        allowsInteractiveFallback armed: Bool = false,
        prepareRestored: Bool = false,
        renew: (@Sendable (PersistedMatrixSession) throws(MatrixClientFailure) -> Bool)? = nil,
        existingOnly: Bool = false,
        expectedEpoch epoch: UInt64?
    ) async throws(MatrixClientFailure) -> (origin: String, token: String, admission: MatrixAccountAdmission?, prepare: Bool) {
        switch authStrategy {
        case let .staticToken(accessToken):
            if let cachedHomeserverOrigin { return (cachedHomeserverOrigin, accessToken, nil, false) }
            let discovered = try await roomClient.discoverHomeserverOrigin(
                organisationSlug: organisationSlug,
                matrixDomain: matrixDomain
            )
            cachedHomeserverOrigin = discovered
            return (discovered, accessToken, nil, false)

        case let .ssoVault(
            organisationId,
            vaultDeviceId,
            expectedSubjectProvider,
            ssoAuthorizer,
            loadVault,
            saveVault,
            onSessionEstablished
        ):
            // A new transport cannot inherit a persisted credential's authority from a sibling.
            let authorityChanged = lastAuthorityEpoch != epoch
            if authorityChanged {
                dropCachedSession()
                if case .some = homeserverSlug { homeserverResolved = false }
            }
            try await resolveHomeserver()
            let cachedAdmission = try checkAdmitted(armed)
            if let cachedSession {
                // Only while the account is where it was when the session was cached: an account that ended
                // (or moved on) since had that session removed, and its tokens are never sent or spent again.
                guard let cachedAdmission else {
                    return (cachedSession.homeserverOrigin, cachedSession.accessToken, nil, prepareRestored)
                }
                if !cachedAdmission.wasEnded, cachedSessionGeneration == cachedAdmission.generation {
                    return (cachedSession.homeserverOrigin, cachedSession.accessToken, cachedAdmission, prepareRestored)
                }
                dropCachedSession()
            }
            let expectedSubject = try await expectedSubjectProvider()
            // Again after the wait: another operation may have heard a `403` meanwhile.
            let admission = try checkAdmitted(armed)
            // A vault that could not be read throws here, for this operation only: never read as an empty slot.
            if let rawVault = try loadVault(organisationId, vaultDeviceId),
               let restored = try? PersistedMatrixSession.decodeVaultData(rawVault),
               restored.serverName == matrixServerName,
               restored.userId == "@\(expectedSubject):\(matrixServerName)" {
                // Again after the read: a sibling's `403` (and its removal) may have completed while the row
                // was read, and a session read before that removal is never cached, announced or sent.
                guard admissionHolds(admission) else {
                    dropCachedSession()
                    throw .accessEnded
                }
                // A row its writer stored while the record was unconfirmed and has not kept: it is about to be
                // removed and its session logged out, so it is never restored. Only this operation stops.
                if let restoredSessionUnkept, restoredSessionUnkept(restored.accessToken) {
                    dropCachedSession()
                    throw .serviceUnavailable
                }
                if authorityChanged, let revalidateRecovery,
                   try await !revalidateRecovery(restored) {
                    throw .serviceUnavailable
                }
                if let renew, try renew(restored),
                   let renewed = try await exchangedSession(.periodicRenewal, expectedSubject: expectedSubject,
                        allowsSignInPrompt: false, armed: false, admission: admission,
                        organisationId: organisationId, vaultDeviceId: vaultDeviceId,
                        replacing: restored, expectedEpoch: epoch) {
                    try ensureAuthorityHolds(epoch)
                    let held = try await store(renewed, issued: true, admission: admission, organisationId: organisationId,
                                               vaultDeviceId: vaultDeviceId, saveVault: saveVault, expectedEpoch: epoch)
                    try ensureAuthorityHolds(epoch)
                    try await prepareSession?(renewed)
                    try ensureAdmissionHolds(held)
                    try ensureAuthorityHolds(epoch)
                    lastAuthorityEpoch = epoch
                    cache(renewed, admission: held)
                    onSessionEstablished?(renewed)
                    return (renewed.homeserverOrigin, renewed.accessToken, held, false)
                }
                try ensureAdmissionHolds(admission)
                try ensureAuthorityHolds(epoch)
                lastAuthorityEpoch = epoch
                cache(restored, admission: admission)
                if !prepareRestored { onSessionEstablished?(restored) }
                return (restored.homeserverOrigin, restored.accessToken, admission, prepareRestored)
            }
            guard !existingOnly else { throw .notFound }
            let authenticated: PersistedMatrixSession
            if let exchanged = try await exchangedSession(.noSession, expectedSubject: expectedSubject,
                                                          allowsSignInPrompt: allowsSignInPrompt, armed: armed, admission: admission,
                                                          organisationId: organisationId, vaultDeviceId: vaultDeviceId,
                                                          expectedEpoch: epoch) {
                authenticated = exchanged
            } else {
                guard allowsSignInPrompt else { throw .unauthorized }
                let discovered = try await roomClient.discoverHomeserverOrigin(
                    organisationSlug: organisationSlug,
                    matrixDomain: matrixDomain
                )
                try ensureAdmissionHolds(admission)
                authenticated = try await ssoLogin(homeserverOrigin: discovered, expectedSubject: expectedSubject,
                                                   vaultDeviceId: vaultDeviceId, ssoAuthorizer: ssoAuthorizer,
                                                   admission: admission, expectedEpoch: epoch)
            }
            try ensureAuthorityHolds(epoch)
            let held = try await store(authenticated, issued: true, admission: admission,
                                       organisationId: organisationId, vaultDeviceId: vaultDeviceId,
                                       saveVault: saveVault, expectedEpoch: epoch)
            try ensureAuthorityHolds(epoch)
            try await prepareSession?(authenticated)
            try ensureAdmissionHolds(held)
            try ensureAuthorityHolds(epoch)
            lastAuthorityEpoch = epoch
            cache(authenticated, admission: held)
            onSessionEstablished?(authenticated)
            return (authenticated.homeserverOrigin, authenticated.accessToken, held, false)
        }
    }

    /// An exchanged session for this homeserver, or `nil` when the interactive path applies. Never opens
    /// the sign-in sheet itself. With the exchange on, "not offered" (no URL, a refused URL, Core unreadable)
    /// and "unavailable" are one case: the sign-in sheet may stand in only where this platform supports it
    /// (`.serviceUnavailable` otherwise) and only behind the member's own tap (`.interactionRequired` until
    /// then, polls included); where it does not, a poll sees a lost connection (`.unauthorized`). A `403` removes this homeserver's session.
    private func exchangedSession(
        _ reason: MatrixExchangeReason,
        expectedSubject: String,
        allowsSignInPrompt: Bool,
        armed: Bool,
        admission: MatrixAccountAdmission?,
        organisationId: String,
        vaultDeviceId: String,
        replacing: PersistedMatrixSession? = nil,
        expectedEpoch: UInt64? = nil
    ) async throws(MatrixClientFailure) -> PersistedMatrixSession? {
        guard let sessionExchanger else { return nil }
        let expectedUserId = "@\(expectedSubject):\(matrixServerName)"
        let superseded = recoverySuperseded
        let reserve = beginDeviceLogout
        let current = admissionCurrent
        let epochCheck = authorityEpoch
        // A session that arrives once the attempt was abandoned is logged out, unless a sibling's session on
        // the same device owns the account now (a recovery, or a store at this same generation with another
        // token, asked with the session's own token): that logout would end the sibling's device. The device's
        // logout is reserved in the same step and released once the exchange (and its logout) returned.
        let leases = DeviceLogoutLeases()
        let shouldLogoutCancelled: @Sendable (String?, String) -> Bool = { deviceId, accessToken in
            if let expectedEpoch, let epochCheck, epochCheck() != expectedEpoch { return false }
            if let reserve {
                guard let lease = reserve(admission, deviceId, accessToken) else { return false }
                leases.add(lease)
                return true
            }
            guard let deviceId, let admission, let superseded else { return true }
            return !superseded(admission, deviceId, accessToken)
        }
        defer { leases.finishAll() }
        // Check the authority and admission before every ID token and every `POST`, including retries.
        let stopped = ExchangeStopFlag()
        let beforeSubmit: @Sendable () throws(MatrixClientFailure) -> Void = { () throws(MatrixClientFailure) in
            if let expectedEpoch, let epochCheck, epochCheck() != expectedEpoch {
                stopped.set()
                throw MatrixClientFailure.serviceUnavailable
            }
            guard let admission, let current else { return }
            guard current(admission) else {
                stopped.set()
                throw MatrixClientFailure.accessEnded
            }
        }
        let result: MatrixExchangeResult
        do {
            result = try await sessionExchanger(MatrixExchangeRequest(
                reason: reason, serverName: matrixServerName, expectedUserId: expectedUserId,
                shouldLogoutCancelled: shouldLogoutCancelled, beforeSubmit: beforeSubmit))
        } catch {
            // A local gate refusal drops the cached copy only. A `403` received from the server ends access.
            if stopped.isSet, error == .accessEnded || error == .serviceUnavailable {
                dropCachedSession()
                throw error
            }
            if error == .accessEnded { endAccess(organisationId: organisationId, vaultDeviceId: vaultDeviceId) }
            throw error
        }
        switch result {
        case let .session(session):
            // Checked again here: the session must be this member's, on this homeserver.
            guard session.serverName == matrixServerName, session.userId == expectedUserId else {
                try ensureAuthorityHolds(expectedEpoch)
                await dispose(session, expectedEpoch: expectedEpoch)
                throw .forbidden
            }
            if let replacing, MatrixSessionExchangeEndpoint.isExchangedDevice(replacing.deviceId),
               replacing.deviceId != session.deviceId {
                try ensureAuthorityHolds(expectedEpoch)
                await dispose(session, expectedEpoch: expectedEpoch)
                throw .protocolViolation
            }
            return session
        case .notOffered, .unavailable:
            // The authority or admission may have changed while the exchange ran.
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            // Where the fallback works, a poll says so too: "Open messages" shows at once, the sheet never opens.
            if interactiveFallbackAvailable, !allowsSignInPrompt { throw .interactionRequired }
            guard allowsSignInPrompt else { throw .unauthorized }
            guard interactiveFallbackAvailable else { throw .serviceUnavailable }
            guard armed else { throw .interactionRequired }
            return nil
        }
    }

    /// This homeserver ended the member's access: its session goes from memory and from the vault, with its
    /// pushers. Other homeservers' sessions and the Core realm grant are not touched.
    private func endAccess(organisationId: String, vaultDeviceId: String) {
        dropCachedSession()
        // A failed removal is recorded by the callback; the account then stays blocked (`admitAccount`). The
        // generation comes back from under the record's lock and is handed on as is.
        let endedGeneration = forgetVault?(organisationId, vaultDeviceId) ?? nil
        onAccessEnded?(endedGeneration)
    }

    /// `allowsInteractiveFallback` is this one operation's: the member's tap that started it.
    private func withAuthenticatedRetry<T: Sendable>(
        allowsSignInPrompt: Bool = true,
        allowsInteractiveFallback armed: Bool = false,
        prepareRestored: Bool = false,
        renew: (@Sendable (PersistedMatrixSession) throws(MatrixClientFailure) -> Bool)? = nil,
        existingOnly: Bool = false,
        _ operation: (_ origin: String, _ token: String, _ admission: MatrixAccountAdmission?, _ expectedEpoch: UInt64?) async throws -> T
    ) async throws(MatrixClientFailure) -> T {
        let epoch = authorityEpoch?()
        let (origin, token, startAdmission, prepare) = try await resolveAuthenticatedContext(
            allowsSignInPrompt: allowsSignInPrompt, allowsInteractiveFallback: armed,
            prepareRestored: prepareRestored, renew: renew, existingOnly: existingOnly, expectedEpoch: epoch)
        // Again right before the bearer leaves: a `403`, or a marker write a relaunch could lose, may have
        // landed while the context was resolved.
        try ensureAuthorityHolds(epoch)
        try ensureAdmissionHolds(startAdmission)
        do {
            if prepare, let restored = cachedSession, restored.accessToken == token {
                try await prepareSession?(restored)
                try ensureAuthorityHolds(epoch)
                if case let .ssoVault(_, _, _, _, _, _, onEstablished) = authStrategy {
                    onEstablished?(restored)
                }
                try ensureAdmissionHolds(startAdmission)
            }
            return try await operation(origin, token, startAdmission, epoch)
        } catch let failure as MatrixClientFailure {
            guard failure == .unauthorized || failure == .deviceDeleted,
                  case .ssoVault = authStrategy else {
                throw failure
            }
            // If another concurrent call already rotated/recovered the cached session under the same
            // authority & admission generation, reuse it immediately rather than re-spending the old refresh token.
            if let alreadyFresh = cachedSession,
               alreadyFresh.accessToken != token,
               authorityHolds(epoch),
               admissionHolds(startAdmission),
               (startAdmission == nil || (startAdmission?.wasEnded == false && cachedSessionGeneration == startAdmission?.generation)) {
                try ensureAuthorityHolds(epoch)
                try ensureAdmissionHolds(startAdmission)
                do {
                    return try await operation(alreadyFresh.homeserverOrigin, alreadyFresh.accessToken, startAdmission, epoch)
                } catch let retryFailure as MatrixClientFailure {
                    throw retryFailure
                } catch {
                    throw .protocolViolation
                }
            }
            let recoveryKey = AuthRecoveryKey(
                account: ownUserId,
                homeserver: matrixServerName,
                failedToken: token
            )
            let (recovered, held): (PersistedMatrixSession, MatrixAccountAdmission?)
            if let existingRecovery = inFlightAuthRecoveries[recoveryKey] {
                do {
                    (recovered, held) = try await existingRecovery.value
                } catch let recoveryFailure as MatrixClientFailure {
                    throw recoveryFailure
                } catch {
                    throw .protocolViolation
                }
            } else {
                let recoveryTask = Task<(PersistedMatrixSession, MatrixAccountAdmission?), Error> { [self] in
                    try await self.performAuthenticatedRecovery(
                        failure: failure,
                        origin: origin,
                        allowsSignInPrompt: allowsSignInPrompt,
                        armed: armed,
                        startAdmission: startAdmission,
                        epoch: epoch
                    )
                }
                inFlightAuthRecoveries[recoveryKey] = recoveryTask
                defer {
                    if inFlightAuthRecoveries[recoveryKey] == recoveryTask {
                        inFlightAuthRecoveries.removeValue(forKey: recoveryKey)
                    }
                }
                do {
                    (recovered, held) = try await recoveryTask.value
                } catch let recoveryFailure as MatrixClientFailure {
                    throw recoveryFailure
                } catch {
                    throw .protocolViolation
                }
            }
            guard admissionHolds(held) else {
                dropCachedSession()
                throw .accessEnded
            }
            do {
                try ensureAuthorityHolds(epoch)
                return try await operation(recovered.homeserverOrigin, recovered.accessToken, held, epoch)
            } catch let retryFailure as MatrixClientFailure {
                throw retryFailure
            } catch {
                throw .protocolViolation
            }
        } catch {
            throw .protocolViolation
        }
    }

    private func performAuthenticatedRecovery(
        failure: MatrixClientFailure,
        origin: String,
        allowsSignInPrompt: Bool,
        armed: Bool,
        startAdmission: MatrixAccountAdmission?,
        epoch: UInt64?
    ) async throws(MatrixClientFailure) -> (PersistedMatrixSession, MatrixAccountAdmission?) {
        guard case let .ssoVault(
            organisationId,
            vaultDeviceId,
            expectedSubjectProvider,
            ssoAuthorizer,
            _,
            saveVault,
            onSessionEstablished
        ) = authStrategy else {
            throw failure
        }
        let current = cachedSession
        // Gated, a session dropped while the operation ran (a sibling's `403`, the app's forget) still gets
        // its retry: a fresh exchange, as for a removed session. Ungated, there is nothing to refresh.
        guard current != nil || startAdmission != nil else { throw failure }
        let homeserverOrigin = current?.homeserverOrigin ?? origin
        let expectedSubject = try await expectedSubjectProvider()
        // Another operation may have heard a `403` while this one waited.
        let admission = try checkAdmitted(armed)
        // A `403` recorded since this operation started (its stored session removed, perhaps only by the
        // admission just above): `current` is gone, and its refresh token is never spent. A fresh exchange.
        // An account admitted as ended had its stored session removed too.
        let canRefresh: Bool
        if let current, let revalidateRecovery { canRefresh = try await revalidateRecovery(current) }
        else { canRefresh = true }
        try ensureAuthorityHolds(epoch)
        try ensureAdmissionHolds(admission)
        let currentRemoved = current == nil || (startAdmission != nil
            && (admission?.generation != startAdmission?.generation || admission?.wasEnded == true))
        if currentRemoved {
            dropCachedSession()
        }
        let deviceWasDeleted: Bool
        if failure == .deviceDeleted, case .some = revalidateRecovery, case .some = sessionExchanger {
            deviceWasDeleted = true
        } else { deviceWasDeleted = false }
        let recovered: PersistedMatrixSession
        var issued = true
        if currentRemoved {
            if let exchanged = try await exchangedSession(.noSession, expectedSubject: expectedSubject,
                                                          allowsSignInPrompt: allowsSignInPrompt, armed: armed,
                                                          admission: admission, organisationId: organisationId,
                                                          vaultDeviceId: vaultDeviceId, expectedEpoch: epoch) {
                recovered = exchanged
            } else {
                guard allowsSignInPrompt else { throw .unauthorized }
                recovered = try await ssoLogin(homeserverOrigin: homeserverOrigin, expectedSubject: expectedSubject,
                    vaultDeviceId: vaultDeviceId, ssoAuthorizer: ssoAuthorizer,
                    admission: admission, expectedEpoch: epoch)
            }
        } else if canRefresh, !deviceWasDeleted,
                  let current, let refreshToken = current.refreshToken {
            do {
                let refreshed = try await roomClient.refreshSession(
                    homeserverOrigin: current.homeserverOrigin,
                    refreshToken: refreshToken
                )
                recovered = try PersistedMatrixSession(
                    homeserverOrigin: current.homeserverOrigin,
                    serverName: current.serverName,
                    userId: current.userId,
                    deviceId: current.deviceId,
                    accessToken: refreshed.accessToken,
                    refreshToken: refreshed.refreshToken ?? refreshToken
                )
                issued = false
            } catch let refreshFailure where refreshFailure == .unauthorized || refreshFailure == .deviceDeleted || refreshFailure == .forbidden {
                if let exchanged = try await exchangedSession(.refreshRefused, expectedSubject: expectedSubject,
                                                              allowsSignInPrompt: allowsSignInPrompt, armed: armed,
                                                              admission: admission, organisationId: organisationId,
                                                              vaultDeviceId: vaultDeviceId, replacing: current,
                                                              expectedEpoch: epoch) {
                    recovered = exchanged
                } else {
                    guard allowsSignInPrompt else { throw .unauthorized }
                    recovered = try await ssoLogin(homeserverOrigin: current.homeserverOrigin, expectedSubject: expectedSubject,
                        vaultDeviceId: vaultDeviceId, ssoAuthorizer: ssoAuthorizer,
                        admission: admission, expectedEpoch: epoch)
                }
            }
        } else if let exchanged = try await exchangedSession(.refreshRefused, expectedSubject: expectedSubject,
                                                             allowsSignInPrompt: allowsSignInPrompt, armed: armed,
                                                             admission: admission, organisationId: organisationId,
                                                             vaultDeviceId: vaultDeviceId, replacing: current,
                                                             expectedEpoch: epoch) {
            recovered = exchanged
        } else {
            guard allowsSignInPrompt else { throw .unauthorized }
            recovered = try await ssoLogin(homeserverOrigin: homeserverOrigin, expectedSubject: expectedSubject,
                vaultDeviceId: vaultDeviceId, ssoAuthorizer: ssoAuthorizer,
                admission: admission, expectedEpoch: epoch)
        }
        try ensureAuthorityHolds(epoch)
        let held = try await store(recovered, issued: issued, admission: admission,
                                   organisationId: organisationId, vaultDeviceId: vaultDeviceId,
                                   saveVault: saveVault, expectedEpoch: epoch)
        try ensureAuthorityHolds(epoch)
        try await prepareSession?(recovered)
        try ensureAdmissionHolds(held)
        try ensureAuthorityHolds(epoch)
        lastAuthorityEpoch = epoch
        cache(recovered, admission: held)
        onSessionEstablished?(recovered)
        return (recovered, held)
    }

    public func updateChannelSecurity(organisationId: String, channelId: String, isConfidential: Bool?) async {
        await roomClient.updateChannelSecurity(organisationId: organisationId, channelId: channelId, isConfidential: isConfidential)
    }

    public func bootstrapRoom(
        organisationId: String,
        channelId: String
    ) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch) {
        try await bootstrapRoom(organisationId: organisationId, channelId: channelId, allowsInteractiveFallback: false)
    }

    public func bootstrapRoom(
        organisationId: String,
        channelId: String,
        allowsInteractiveFallback: Bool
    ) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch) {
        guard TrustPolicy.canonicalNonNilUUID(organisationId) else { throw .invalidInput }
        let confidential: Bool?
        if let fetchWorkspace {
            confidential = try MatrixRoomClient.channelConfidentiality(await fetchWorkspace(organisationId), channelId: channelId)
        } else {
            confidential = try await roomClient.channelConfidentiality(organisationId: organisationId, channelId: channelId)
        }
        return try await withAuthenticatedRetry(allowsInteractiveFallback: allowsInteractiveFallback) { origin, token, admission, expectedEpoch in
            // Recheck authority and admission before each request.
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            let roomId = try await roomClient.resolveChannelRoomId(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                channelId: channelId,
                serverName: matrixServerName
            )
            await roomClient.bindChannelSecurity(organisationId: organisationId, channelId: channelId, origin: origin, roomId: roomId.rawValue, isConfidential: confidential)
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            try await roomClient.joinRoom(homeserverOrigin: origin, matrixAccessToken: token, roomId: roomId.rawValue)
            try ensureAdmissionHolds(admission)
            let batch = try await gatedSync(origin: origin, token: token, roomId: roomId.rawValue, since: nil,
                                            admission: admission, expectedEpoch: expectedEpoch)
            return (roomId.rawValue, batch)
        }
    }

    public func bootstrapDirectRoom(
        roomId: String,
        allowsInteractiveFallback: Bool = false
    ) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch) {
        guard DirectConversations.isMatrixRoomId(roomId) else { throw .invalidInput }
        return try await withAuthenticatedRetry(allowsInteractiveFallback: allowsInteractiveFallback) { origin, token, admission, expectedEpoch in
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            try await roomClient.bindDirectRoomSecurity(origin: origin, roomId: roomId)
            try await roomClient.joinRoom(homeserverOrigin: origin, matrixAccessToken: token, roomId: roomId)
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            let batch = try await gatedSync(origin: origin, token: token, roomId: roomId, since: nil,
                                            admission: admission, expectedEpoch: expectedEpoch)
            return (roomId, batch)
        }
    }

    public func syncRoom(roomId: String, since: String?) async throws(MatrixClientFailure) -> MatrixSyncBatch {
        try await syncRoom(roomId: roomId, since: since, allowsSignInPrompt: true)
    }

    public func syncRoom(roomId: String, since: String?, allowsSignInPrompt: Bool) async throws(MatrixClientFailure) -> MatrixSyncBatch {
        try await syncRoom(roomId: roomId, since: since, allowsSignInPrompt: allowsSignInPrompt,
                           allowsInteractiveFallback: false)
    }

    public func syncRoom(roomId: String, since: String?, allowsSignInPrompt: Bool,
                         allowsInteractiveFallback: Bool) async throws(MatrixClientFailure) -> MatrixSyncBatch {
        try await withAuthenticatedRetry(allowsSignInPrompt: allowsSignInPrompt,
                                         allowsInteractiveFallback: allowsInteractiveFallback) { origin, token, admission, expectedEpoch in
            try await gatedSync(origin: origin, token: token, roomId: roomId, since: since,
                                admission: admission, expectedEpoch: expectedEpoch)
        }
    }

    /// Once the room `/sync` reaches the front of the queue, recheck authority and admission before sending.
    private func gatedSync(origin: String, token: String, roomId: String, since: String?,
                           admission: MatrixAccountAdmission?,
                           expectedEpoch: UInt64?) async throws(MatrixClientFailure) -> MatrixSyncBatch {
        let current = admissionCurrent
        let epochCheck = authorityEpoch
        let stopped = ExchangeStopFlag()
        let beforeRequest: @Sendable () throws(MatrixClientFailure) -> Void = { () throws(MatrixClientFailure) in
            if let expectedEpoch, let epochCheck, epochCheck() != expectedEpoch {
                stopped.set()
                throw MatrixClientFailure.serviceUnavailable
            }
            guard let admission, let current else { return }
            guard current(admission) else {
                stopped.set()
                throw MatrixClientFailure.accessEnded
            }
        }
        do {
            return try await roomClient.sync(homeserverOrigin: origin, matrixAccessToken: token, roomId: roomId,
                                             since: since, beforeRequest: beforeRequest)
        } catch {
            if stopped.isSet { dropCachedSession() }
            throw error
        }
    }

    public func backfillRoomPage(roomId: String, fromToken: String, toToken: String?, limit: Int) async throws(MatrixClientFailure) -> MatrixTimelinePage {
        try await self.withAuthenticatedRetry { origin, token, _, _ in
            try await self.roomClient.fetchRoomMessagePage(homeserverOrigin: origin, matrixAccessToken: token,
                roomId: roomId, fromToken: fromToken, toToken: toToken, limit: limit)
        }
    }

    public func backfillRoomMessages(
        roomId: String,
        fromToken: String,
        limit: Int
    ) async throws(MatrixClientFailure) -> [MatrixRawTimelineEvent] {
        try await backfillRoomMessages(roomId: roomId, fromToken: fromToken, limit: limit, allowsSignInPrompt: true)
    }

    public func backfillRoomMessages(
        roomId: String,
        fromToken: String,
        limit: Int,
        allowsSignInPrompt: Bool
    ) async throws(MatrixClientFailure) -> [MatrixRawTimelineEvent] {
        try await withAuthenticatedRetry(allowsSignInPrompt: allowsSignInPrompt) { origin, token, _, _ in
            try await roomClient.fetchRoomMessages(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                roomId: roomId,
                fromToken: fromToken,
                limit: limit
            )
        }
    }

    public func sendMessage(
        roomId: String,
        transactionId: String,
        body: String,
        replyToEventId: String?,
        attachments: [AttachmentMetadataRef]
    ) async throws(MatrixClientFailure) -> String {
        guard let origin = cachedHomeserverOrigin else { throw .plaintextForbidden }
        try await roomClient.requirePlaintextAllowed(origin: origin, roomId: roomId)
        return try await withAuthenticatedRetry { origin, token, _, _ in
            try await roomClient.sendTextMessage(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                roomId: roomId,
                transactionId: transactionId,
                body: body,
                replyToEventId: replyToEventId,
                attachments: attachments
            )
        }
    }

    public func editMessage(
        roomId: String,
        transactionId: String,
        targetEventId: String,
        newBody: String
    ) async throws(MatrixClientFailure) -> String {
        guard let origin = cachedHomeserverOrigin else { throw .plaintextForbidden }
        try await roomClient.requirePlaintextAllowed(origin: origin, roomId: roomId)
        return try await withAuthenticatedRetry { origin, token, _, _ in
            try await roomClient.editMessage(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                roomId: roomId,
                transactionId: transactionId,
                targetEventId: targetEventId,
                newBody: newBody
            )
        }
    }

    public func redactEvent(
        roomId: String,
        transactionId: String,
        targetEventId: String
    ) async throws(MatrixClientFailure) -> String {
        guard let origin = cachedHomeserverOrigin else { throw .plaintextForbidden }
        try await roomClient.requirePlaintextAllowed(origin: origin, roomId: roomId)
        return try await withAuthenticatedRetry { origin, token, _, _ in
            try await roomClient.redactEvent(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                roomId: roomId,
                transactionId: transactionId,
                targetEventId: targetEventId
            )
        }
    }

    public func sendReaction(
        roomId: String,
        transactionId: String,
        targetEventId: String,
        emojiKey: String
    ) async throws(MatrixClientFailure) -> String {
        guard let origin = cachedHomeserverOrigin else { throw .plaintextForbidden }
        try await roomClient.requirePlaintextAllowed(origin: origin, roomId: roomId)
        return try await withAuthenticatedRetry { origin, token, _, _ in
            try await roomClient.sendReaction(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                roomId: roomId,
                transactionId: transactionId,
                targetEventId: targetEventId,
                emojiKey: emojiKey
            )
        }
    }

    public func uploadAttachment(
        organisationId: String,
        channelId: String,
        payload: AttachmentUploadPayload
    ) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        try await uploadAttachment(
            organisationId: organisationId,
            channelId: channelId,
            payload: payload,
            onTicketCreated: nil
        )
    }

    public func uploadAttachment(
        organisationId: String,
        channelId: String,
        payload: AttachmentUploadPayload,
        onTicketCreated: (@Sendable (String) -> Void)?
    ) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        try await roomClient.uploadAttachment(
            organisationId: organisationId,
            channelId: channelId,
            roomId: nil,
            homeserverOrigin: cachedHomeserverOrigin,
            payload: payload,
            onTicketCreated: onTicketCreated
        )
    }

    public func uploadRoomAttachment(
        organisationId: String,
        roomId: String,
        payload: AttachmentUploadPayload,
        onTicketCreated: (@Sendable (String) -> Void)?
    ) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        // Fail-closed if homeserver origin is uncached or room plaintext was not proven.
        guard let origin = cachedHomeserverOrigin else { throw .plaintextForbidden }
        try await roomClient.requirePlaintextAllowed(origin: origin, roomId: roomId)
        return try await roomClient.uploadAttachment(
            organisationId: organisationId,
            channelId: nil,
            roomId: roomId,
            homeserverOrigin: origin,
            payload: payload,
            onTicketCreated: onTicketCreated
        )
    }

    public func resolveAttachmentDownload(
        organisationId: String,
        attachmentId: String
    ) async throws(MatrixClientFailure) -> AttachmentDownloadResolution {
        try await roomClient.resolveAttachmentDownload(
            organisationId: organisationId,
            attachmentId: attachmentId
        )
    }

    public func downloadAttachmentBytes(
        resolution: AttachmentDownloadResolution,
        expectedSha256: String?,
        expectedSizeBytes: Int?
    ) async throws(MatrixClientFailure) -> Data {
        try await roomClient.downloadAttachmentBytes(
            resolution: resolution,
            expectedSha256: expectedSha256,
            expectedSizeBytes: expectedSizeBytes
        )
    }

    public func cancelAttachmentUpload(
        organisationId: String,
        attachmentId: String
    ) async throws(MatrixClientFailure) {
        try await roomClient.cancelAttachmentUpload(
            organisationId: organisationId,
            attachmentId: attachmentId
        )
    }

    private func makeRequestGate(
        admission: MatrixAccountAdmission?,
        expectedEpoch: UInt64?
    ) -> @Sendable () throws(MatrixClientFailure) -> Void {
        let current = admissionCurrent
        let epochCheck = authorityEpoch
        return { () throws(MatrixClientFailure) in
            if let expectedEpoch, let epochCheck, epochCheck() != expectedEpoch {
                throw MatrixClientFailure.serviceUnavailable
            }
            guard let admission, let current else { return }
            guard current(admission) else {
                throw MatrixClientFailure.accessEnded
            }
        }
    }

    public func inviteToRoom(
        roomId: String,
        userId: String
    ) async throws(MatrixClientFailure) {
        try await withAuthenticatedRetry { origin, token, admission, expectedEpoch in
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            try await roomClient.inviteToRoom(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                roomId: roomId,
                userId: userId
            )
        }
    }

    public func fetchCapabilities() async throws(MatrixClientFailure) -> MatrixCapabilities {
        try await withAuthenticatedRetry(allowsSignInPrompt: false) { origin, token, admission, expectedEpoch in
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            return try await roomClient.fetchCapabilities(homeserverOrigin: origin, matrixAccessToken: token)
        }
    }

    // MARK: - Direct Messages Transport (reusing the single authenticated session/token transport)

    public func getDirectAccountData(allowsSignInPrompt: Bool = false) async throws(MatrixClientFailure) -> [String: [String]] {
        try await withAuthenticatedRetry(allowsSignInPrompt: allowsSignInPrompt) { origin, token, admission, expectedEpoch in
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            return try await roomClient.getDirectAccountData(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                userId: self.ownUserId
            )
        }
    }

    @discardableResult
    public func updateDirectAccountData(
        allowsSignInPrompt: Bool = true,
        transform: @escaping @Sendable ([String: [String]]) -> [String: [String]]
    ) async throws(MatrixClientFailure) -> [String: [String]] {
        try await withAuthenticatedRetry(allowsSignInPrompt: allowsSignInPrompt) { origin, token, admission, expectedEpoch in
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            let gate = makeRequestGate(admission: admission, expectedEpoch: expectedEpoch)
            return try await roomClient.updateDirectAccountData(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                userId: self.ownUserId,
                beforeRequest: gate,
                transform: transform
            )
        }
    }

    public func openOrCreateDirectRoom(
        invitees: [String],
        knownJoinedRoomIds: Set<String> = []
    ) async throws(MatrixClientFailure) -> String {
        let people: [String]
        do {
            people = try DirectConversations.directPeople(invitees, ownUserId: ownUserId)
        } catch {
            throw .invalidInput
        }
        // Coalesce concurrent creation attempts for the exact same sorted participant set.
        let participantKey = people.joined(separator: "\n")
        if let existingTask = inFlightDirectCreations[participantKey] {
            do {
                return try await existingTask.value
            } catch let failure as MatrixClientFailure {
                throw failure
            } catch {
                throw .protocolViolation
            }
        }
        let creationTask = Task<String, Error> { [self] in
            try await self.performOpenOrCreateDirectRoom(
                people: people,
                knownJoinedRoomIds: knownJoinedRoomIds
            )
        }
        inFlightDirectCreations[participantKey] = creationTask
        defer {
            if inFlightDirectCreations[participantKey] == creationTask {
                inFlightDirectCreations.removeValue(forKey: participantKey)
            }
        }
        do {
            return try await creationTask.value
        } catch let failure as MatrixClientFailure {
            throw failure
        } catch {
            throw .protocolViolation
        }
    }

    private func performOpenOrCreateDirectRoom(
        people: [String],
        knownJoinedRoomIds: Set<String>
    ) async throws(MatrixClientFailure) -> String {
        let participantKey = people.joined(separator: "\n")
        // Step 1: Reuse a pending newly created room (from an earlier partial failure after createRoom),
        // or an existing *joined* room in `m.direct`; only call `POST /createRoom` when neither exists.
        let (roomId, created): (String, Bool)
        if let pendingRoomId = pendingDirectRooms[participantKey] {
            roomId = pendingRoomId
            created = true
        } else {
            let step1: (String, Bool) = try await withAuthenticatedRetry(allowsSignInPrompt: true) { origin, token, admission, expectedEpoch in
                try ensureAuthorityHolds(expectedEpoch)
                try ensureAdmissionHolds(admission)
                let currentMap = try await roomClient.getDirectAccountData(
                    homeserverOrigin: origin,
                    matrixAccessToken: token,
                    userId: self.ownUserId
                )
                let rooms = DirectConversations.directRooms(from: currentMap)
                // Only reuse rooms confirmed joined (never treat an empty joined set as "all rooms joined").
                if let existing = DirectConversations.existingDirect(
                    rooms: rooms,
                    people: people,
                    isJoined: { knownJoinedRoomIds.contains($0) }
                ) {
                    return (existing, false)
                }
                try ensureAuthorityHolds(expectedEpoch)
                try ensureAdmissionHolds(admission)
                let createdRoomId = try await roomClient.createDirectRoom(
                    homeserverOrigin: origin,
                    matrixAccessToken: token,
                    ownUserId: self.ownUserId,
                    invitees: people
                )
                return (createdRoomId, true)
            }
            roomId = step1.0
            created = step1.1
            if created {
                pendingDirectRooms[participantKey] = roomId
            }
        }

        guard created else { return roomId }

        // Step 2: Set `m.room.history_visibility = "invited"` in its own retryable request.
        try await withAuthenticatedRetry(allowsSignInPrompt: true) { origin, token, admission, expectedEpoch in
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            try await roomClient.setRoomHistoryVisibility(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                roomId: roomId,
                visibility: "invited"
            )
        }

        // Step 3: Register in `m.direct` via serialized RMW in its own retryable request.
        _ = try await updateDirectAccountData(allowsSignInPrompt: true) { latest in
            DirectConversations.withDirect(latest, roomId: roomId, people: people)
        }
        // Only clear pending room cache once both history_visibility and m.direct succeeded.
        if pendingDirectRooms[participantKey] == roomId {
            pendingDirectRooms.removeValue(forKey: participantKey)
        }
        return roomId
    }

    public func acceptDirectInvite(roomId: String, inviterUserId: String) async throws(MatrixClientFailure) {
        try await withAuthenticatedRetry(allowsSignInPrompt: true) { origin, token, admission, expectedEpoch in
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            try await roomClient.joinRoom(homeserverOrigin: origin, matrixAccessToken: token, roomId: roomId)
        }
        _ = try await updateDirectAccountData(allowsSignInPrompt: true) { latest in
            DirectConversations.withDirect(latest, roomId: roomId, people: [inviterUserId])
        }
    }

    public func declineOrLeaveDirectRoom(roomId: String) async throws(MatrixClientFailure) {
        try await withAuthenticatedRetry(allowsSignInPrompt: true) { origin, token, admission, expectedEpoch in
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            try await roomClient.leaveRoom(homeserverOrigin: origin, matrixAccessToken: token, roomId: roomId)
        }
        // Propagate `m.direct` cleanup failure so callers know whether the map update succeeded.
        _ = try await updateDirectAccountData(allowsSignInPrompt: true) { latest in
            DirectConversations.withoutDirect(latest, roomId: roomId)
        }
    }

    public func searchUserDirectory(query: String, limit: Int = 30) async throws(MatrixClientFailure) -> [MatrixDirectoryUser] {
        try await withAuthenticatedRetry(allowsSignInPrompt: false) { origin, token, admission, expectedEpoch in
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            return try await roomClient.searchUserDirectory(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                ownUserId: self.ownUserId,
                query: query,
                limit: limit
            )
        }
    }

    public func fetchJoinedMembers(roomId: String) async throws(MatrixClientFailure) -> [MatrixDirectoryUser] {
        try await withAuthenticatedRetry(allowsSignInPrompt: false) { origin, token, admission, expectedEpoch in
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            return try await roomClient.fetchJoinedMembers(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                roomId: roomId,
                ownUserId: self.ownUserId
            )
        }
    }

    public func syncDirectRooms(
        directRoomIds: [String],
        since: String?,
        allowsSignInPrompt: Bool = false
    ) async throws(MatrixClientFailure) -> MatrixDirectSyncResult {
        try await withAuthenticatedRetry(allowsSignInPrompt: allowsSignInPrompt) { origin, token, admission, expectedEpoch in
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            return try await roomClient.syncDirectRooms(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                directRoomIds: directRoomIds,
                ownUserId: self.ownUserId,
                since: since
            )
        }
    }

    public func syncDirectInvites(
        since: String?,
        allowsSignInPrompt: Bool = false
    ) async throws(MatrixClientFailure) -> MatrixDirectSyncResult {
        try await withAuthenticatedRetry(allowsSignInPrompt: allowsSignInPrompt) { origin, token, admission, expectedEpoch in
            try ensureAuthorityHolds(expectedEpoch)
            try ensureAdmissionHolds(admission)
            return try await roomClient.syncDirectInvites(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                ownUserId: self.ownUserId,
                since: since
            )
        }
    }

    /// Resolves and joins the voice channel's Matrix room, then trades the authenticated Matrix
    /// access token for a short-lived LiveKit grant via `RoomAccessClient`.
    ///
    /// Enforces D-G5 / R2 fail-closed refusal if `e2ee_required == true` or Matrix encryption is
    /// observed on the room, and retries `/_kodera/rooms/token` at most once after a voice-scoped
    /// Matrix token refresh (never triggering session sign-out/wipe or interactive SSO on a room-access 401).
    public func requestVoiceRoomGrant(
        organisationId: String,
        channelId: String,
        knownRoomId: String? = nil,
        allowsInteractiveFallback: Bool = true
    ) async throws(RoomAccessProblem) -> RoomGrant {
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(channelId) else {
            throw .malformed
        }

        let context: (origin: String, token: String, roomId: String, admission: MatrixAccountAdmission?, expectedEpoch: UInt64?)
        do {
            context = try await withAuthenticatedRetry(allowsInteractiveFallback: allowsInteractiveFallback) { origin, token, admission, expectedEpoch in
                try ensureAuthorityHolds(expectedEpoch)
                try ensureAdmissionHolds(admission)
                let resolvedRoomId: String
                if let knownRoomId, (try? MatrixRoomId(knownRoomId)) != nil {
                    resolvedRoomId = knownRoomId
                } else {
                    let roomId = try await roomClient.resolveChannelRoomId(
                        homeserverOrigin: origin,
                        matrixAccessToken: token,
                        channelId: channelId,
                        serverName: matrixServerName
                    )
                    resolvedRoomId = roomId.rawValue
                }
                if await roomClient.isRoomEncryptionBlocked(origin: origin, roomId: resolvedRoomId) {
                    throw MatrixClientFailure.plaintextForbidden
                }
                try ensureAuthorityHolds(expectedEpoch)
                try ensureAdmissionHolds(admission)
                try await roomClient.joinRoom(homeserverOrigin: origin, matrixAccessToken: token, roomId: resolvedRoomId)
                try ensureAuthorityHolds(expectedEpoch)
                try ensureAdmissionHolds(admission)
                return (origin, token, resolvedRoomId, admission, expectedEpoch)
            }
        } catch let failure {
            switch failure {
            case .unauthorized, .deviceDeleted, .signedOut, .signedOutNotWiped, .interactionRequired, .identityUnavailable:
                throw .unauthenticated
            case .forbidden, .accessEnded, .notFound:
                throw .forbidden
            case .plaintextForbidden:
                throw .confidentialVoiceUnavailable
            case .rateLimited:
                throw .rateLimited(retryAfterSeconds: nil)
            case .invalidInput, .protocolViolation, .payloadTooLarge:
                throw .malformed
            case .transport:
                throw .network
            case .serviceUnavailable:
                throw .unavailable
            }
        }

        if await roomClient.isRoomEncryptionBlocked(origin: context.origin, roomId: context.roomId) {
            throw .confidentialVoiceUnavailable
        }

        let accessClient = roomClient.makeRoomAccessClient()
        let initialToken = context.token
        let admission = context.admission
        let expectedEpoch = context.expectedEpoch
        return try await accessClient.fetchRoomGrant(
            homeserverOrigin: context.origin,
            roomId: context.roomId,
            serverName: matrixServerName,
            currentToken: { initialToken },
            renewToken: { [self] failedToken in
                await self.refreshAccessTokenForVoice(
                    afterUnauthorized: failedToken,
                    admission: admission,
                    expectedEpoch: expectedEpoch
                )
            }
        )
    }

    /// Performs at most one non-destructive Matrix token refresh for a room-access 401, serialized
    /// across concurrent voice token requests. Never triggers interactive SSO, session replacement,
    /// `discard()`, `/logout`, vault wipe, or account sign-out.
    private func refreshAccessTokenForVoice(
        afterUnauthorized failedToken: String,
        admission: MatrixAccountAdmission?,
        expectedEpoch: UInt64?
    ) async -> RoomAccessRenewalOutcome {
        guard !Task.isCancelled,
              authorityHolds(expectedEpoch),
              admissionHolds(admission) else {
            return .unauthenticated
        }
        if let cached = cachedSession, cached.accessToken != failedToken {
            return .renewed(cached.accessToken)
        }
        if let inFlight = voiceRefreshTask {
            let outcome = await withTaskCancellationHandler {
                await inFlight.value
            } onCancel: {
                inFlight.cancel()
            }
            guard authorityHolds(expectedEpoch), admissionHolds(admission) else {
                return .unauthenticated
            }
            return outcome
        }
        let task = Task<RoomAccessRenewalOutcome, Never> { [self] in
            await self.performNonDestructiveVoiceRefresh(
                afterUnauthorized: failedToken,
                admission: admission,
                expectedEpoch: expectedEpoch
            )
        }
        voiceRefreshTask = task
        let outcome = await withTaskCancellationHandler {
            await task.value
        } onCancel: {
            task.cancel()
        }
        if voiceRefreshTask == task {
            voiceRefreshTask = nil
        }
        guard authorityHolds(expectedEpoch), admissionHolds(admission) else {
            return .unauthenticated
        }
        return outcome
    }

    private func performNonDestructiveVoiceRefresh(
        afterUnauthorized failedToken: String,
        admission: MatrixAccountAdmission?,
        expectedEpoch: UInt64?
    ) async -> RoomAccessRenewalOutcome {
        guard !Task.isCancelled,
              authorityHolds(expectedEpoch),
              admissionHolds(admission) else {
            return .unauthenticated
        }
        if let cached = cachedSession, cached.accessToken != failedToken {
            return .renewed(cached.accessToken)
        }
        guard case let .ssoVault(
            organisationId,
            vaultDeviceId,
            _,
            _,
            _,
            saveVault,
            onSessionEstablished
        ) = authStrategy,
              let current = cachedSession,
              let refreshToken = current.refreshToken else {
            return .unauthenticated
        }
        let epoch = expectedEpoch
        do {
            guard !Task.isCancelled,
                  authorityHolds(epoch),
                  admissionHolds(admission) else {
                return .unauthenticated
            }
            let refreshed = try await roomClient.refreshSession(
                homeserverOrigin: current.homeserverOrigin,
                refreshToken: refreshToken
            )
            let recovered = try PersistedMatrixSession(
                homeserverOrigin: current.homeserverOrigin,
                serverName: current.serverName,
                userId: current.userId,
                deviceId: current.deviceId,
                accessToken: refreshed.accessToken,
                refreshToken: refreshed.refreshToken ?? refreshToken
            )
            guard authorityHolds(epoch),
                  admissionHolds(admission),
                  !Task.isCancelled,
                  sessionFence?.isInvalidated != true else {
                // Non-destructive refusal: never call discard() or /logout on a voice refresh.
                return .unauthenticated
            }
            let gate = admissionCurrent
            let deviceGate = canStoreOnDevice
            let epochCheck = authorityEpoch
            let encoded = try recovered.encodeVaultData()
            guard authorityHolds(epoch), !Task.isCancelled else {
                return .unauthenticated
            }
            let saved = try saveVault(organisationId, vaultDeviceId, encoded, {
                if let epoch, let epochCheck, epochCheck() != epoch { return false }
                if let deviceGate, let admission, !deviceGate(admission, recovered.deviceId) { return false }
                guard let admission, let gate else { return true }
                return gate(admission)
            }, {})
            guard saved, admissionHolds(admission) else {
                // Non-destructive refusal: never call discard() or /logout if vault declined the write.
                return .unauthenticated
            }
            cache(recovered, admission: admission)
            onSessionEstablished?(recovered)
            return .renewed(recovered.accessToken)
        } catch let failure {
            switch failure {
            case .transport:
                return .network
            case .serviceUnavailable:
                return .unavailable
            default:
                return .unauthenticated
            }
        }
    }
}

/// Ephemeral, redirect-refusing, byte-bounded HTTP transport for Matrix and presigned object PUT requests.
private final class MatrixHTTPTransport: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    enum Result: Sendable {
        case response(status: Int, body: Data)
        case redirected
        case tooLarge
        case failure(TransportFailure)
    }

    private struct Finish {
        let continuation: CheckedContinuation<Result, Never>
        let result: Result
        let task: URLSessionDataTask?
        let session: URLSession?
    }

    private let protocolClass: URLProtocol.Type?
    private let timeout: TimeInterval
    private let maxResponseBytes: Int
    private let fence: SessionFence?
    private let lock = NSLock()
    private var body = Data()
    private var status: Int?
    private var expectedURL: URL?
    private var task: URLSessionDataTask?
    private var session: URLSession?
    private var continuation: CheckedContinuation<Result, Never>?
    private var selected = false
    private var cancelled = false

    init(protocolClass: URLProtocol.Type?, timeout: TimeInterval, maxResponseBytes: Int, fence: SessionFence?) {
        self.protocolClass = protocolClass
        self.timeout = timeout
        self.maxResponseBytes = maxResponseBytes
        self.fence = fence
    }

    func cancelImmediately() {
        let done = lock.withLock {
            cancelled = true
            return selectLocked(.failure(.other))
        }
        finish(done)
    }

    func perform(
        url: URL,
        method: String,
        bearerToken: String?,
        headers: [String: String],
        body requestBody: Data?
    ) async -> Result {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        request.httpMethod = method
        request.httpShouldHandleCookies = false
        for (name, value) in headers {
            request.setValue(value, forHTTPHeaderField: name)
        }
        if let bearerToken {
            request.setValue("Bearer " + bearerToken, forHTTPHeaderField: "Authorization")
        }
        if let requestBody {
            request.httpBody = requestBody
        }

        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.httpShouldSetCookies = false
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForRequest = timeout
        config.timeoutIntervalForResource = timeout
        if let protocolClass { config.protocolClasses = [protocolClass] }
        let urlSession = URLSession(configuration: config, delegate: self, delegateQueue: nil)

        let fenceToken = fence?.registerCancellation { [weak self] in
            self?.cancelImmediately()
        }
        defer { fence?.unregisterCancellation(fenceToken) }

        return await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                let dataTask = urlSession.dataTask(with: request)
                let immediate = lock.withLock { () -> Finish? in
                    self.session = urlSession
                    self.task = dataTask
                    self.continuation = continuation
                    self.expectedURL = request.url
                    return cancelled ? selectLocked(.failure(.other)) : nil
                }
                if let immediate { finish(immediate) } else { dataTask.resume() }
            }
        } onCancel: {
            self.cancelImmediately()
        }
    }

    private func selectLocked(_ result: Result) -> Finish? {
        guard !selected, let continuation else { return nil }
        selected = true
        let out = Finish(continuation: continuation, result: result, task: task, session: session)
        self.continuation = nil
        self.task = nil
        self.session = nil
        self.expectedURL = nil
        self.status = nil
        self.body = Data()
        return out
    }

    private func finish(_ item: Finish?) {
        guard let item else { return }
        item.task?.cancel()
        item.session?.invalidateAndCancel()
        item.continuation.resume(returning: item.result)
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping @Sendable (URLSession.ResponseDisposition) -> Void
    ) {
        let decision: (Finish?, Bool) = lock.withLock {
            guard !selected else { return (nil, false) }
            guard let http = response as? HTTPURLResponse,
                  http.url?.absoluteString == expectedURL?.absoluteString else {
                return (selectLocked(.redirected), false)
            }
            guard http.expectedContentLength <= Int64(maxResponseBytes) else {
                return (selectLocked(.tooLarge), false)
            }
            status = http.statusCode
            return (nil, true)
        }
        completionHandler(decision.1 ? .allow : .cancel)
        finish(decision.0)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        let overflow = lock.withLock { () -> Finish? in
            guard !selected else { return nil }
            guard data.count <= maxResponseBytes - body.count else {
                return selectLocked(.tooLarge)
            }
            body.append(data)
            return nil
        }
        finish(overflow)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let done = lock.withLock { () -> Finish? in
            if let error { return selectLocked(.failure(Self.mapError(error))) }
            guard let status else { return selectLocked(.redirected) }
            return selectLocked(.response(status: status, body: body))
        }
        finish(done)
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping @Sendable (URLRequest?) -> Void
    ) {
        let done = lock.withLock { selectLocked(.redirected) }
        completionHandler(nil)
        finish(done)
    }

    private static func mapError(_ error: Error) -> TransportFailure {
        switch (error as? URLError)?.code {
        case .timedOut: .timeout
        case .notConnectedToInternet, .networkConnectionLost, .cannotFindHost, .cannotConnectToHost, .dnsLookupFailed:
            .offline
        case .serverCertificateUntrusted, .serverCertificateHasBadDate, .serverCertificateHasUnknownRoot,
             .serverCertificateNotYetValid, .secureConnectionFailed:
            .tls
        default: .other
        }
    }
}
