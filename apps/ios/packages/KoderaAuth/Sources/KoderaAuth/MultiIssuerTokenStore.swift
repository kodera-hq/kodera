import CryptoKit
import Foundation
import KoderaDomain
import Security

/// Failures returned by multi-issuer OIDC storage operations.
public enum MultiIssuerStoreFailure: Error, Equatable, Sendable {
    case invalidIssuer
    case invalidEnvelope
    case keychain(OSStatus, transient: Bool)
    case rollbackUnconfirmed(OSStatus)
    case verificationFailed

    public var isTransient: Bool {
        switch self {
        case .invalidIssuer, .invalidEnvelope: false
        case let .keychain(_, transient): transient
        case .rollbackUnconfirmed, .verificationFailed: true
        }
    }

    public var isRollbackUnconfirmed: Bool {
        if case .rollbackUnconfirmed = self { return true }
        return false
    }

    static func fromKeychain(_ failure: TokenStoreFailure) -> Self {
        switch failure {
        case let .keychain(status):
            // Decode/corrupt data is non-transient; lock/I/O/interaction/entitlement statuses are transient.
            return .keychain(status, transient: status != errSecDecode)
        }
    }

    var asTokenStoreFailure: TokenStoreFailure {
        switch self {
        case let .keychain(status, _), let .rollbackUnconfirmed(status):
            return .keychain(status)
        case .invalidIssuer, .invalidEnvelope, .verificationFailed:
            return .keychain(errSecParam)
        }
    }
}

/// Non-authoritative local space directory entry for multi-space navigation (`F7`).
///
/// Security invariant: this record NEVER stores roles, capabilities, permissions, or access
/// authority. Core `/me` and `/workspace` remain the sole authority whenever a space activates.
public struct KnownSpace: Equatable, Hashable, Identifiable, Sendable {
    public let organisationId: String
    public let slug: String
    public let name: String
    public let issuer: String
    public let realm: String
    public let isDefaultCommunity: Bool
    public let lastKnownUnreadCount: Int
    public let needsReauth: Bool

    public var id: String { "\(issuer)|\(organisationId)" }

    public init(
        organisationId: String,
        slug: String,
        name: String,
        issuer: String,
        realm: String,
        isDefaultCommunity: Bool = false,
        lastKnownUnreadCount: Int = 0,
        needsReauth: Bool = false
    ) {
        self.organisationId = organisationId
        self.slug = slug
        self.name = name
        self.issuer = issuer
        self.realm = realm
        self.isDefaultCommunity = isDefaultCommunity
        self.lastKnownUnreadCount = max(0, lastKnownUnreadCount)
        self.needsReauth = needsReauth
    }

    public var isCommunity: Bool {
        isDefaultCommunity || slug.lowercased() == "community"
    }

    /// Validated canonical issuer string, or `nil` if malformed. Fails closed rather than falling
    /// back to an unvalidated raw issuer string.
    public func canonicalIssuer(loopback: LoopbackPolicy = .refuse) -> String? {
        try? OidcIssuerKey.canonicalize(issuer, loopback: loopback)
    }

    public func spaceKey(loopback: LoopbackPolicy = .refuse) -> String? {
        guard let canonical = canonicalIssuer(loopback: loopback) else { return nil }
        return Self.makeSpaceKey(canonicalIssuer: canonical, organisationId: organisationId)
    }

    public static func makeSpaceKey(canonicalIssuer: String, organisationId: String) -> String {
        "\(canonicalIssuer)|\(organisationId)"
    }

    public func with(
        name: String? = nil,
        isDefaultCommunity: Bool? = nil,
        lastKnownUnreadCount: Int? = nil,
        needsReauth: Bool? = nil
    ) -> KnownSpace {
        KnownSpace(
            organisationId: organisationId,
            slug: slug,
            name: name ?? self.name,
            issuer: issuer,
            realm: realm,
            isDefaultCommunity: isDefaultCommunity ?? self.isDefaultCommunity,
            lastKnownUnreadCount: lastKnownUnreadCount ?? self.lastKnownUnreadCount,
            needsReauth: needsReauth ?? self.needsReauth
        )
    }
}

/// Non-authoritative local space directory, active-issuer pointer, independent issuer inventory,
/// and locally signed-out shared-realm space tombstones.
public struct KnownSpaceDirectory: Equatable, Sendable {
    public static let maxKnownSpaces = 64
    public static let maxSignedOutSpaceKeys = 256
    public static let maxKnownIssuers = 64

    public let activeIssuer: String?
    public let activeOrganisationId: String?
    public let spaces: [KnownSpace]
    /// Locally signed-out `(canonicalIssuer|organisationId)` keys so `/me` does not silently resurrect them.
    public let signedOutSpaceKeys: Set<String>
    /// Independent issuer inventory preserved even if spaces are trimmed or transiently empty.
    public let knownIssuers: Set<String>
    /// Durable set of canonical issuers whose local OIDC wipe failed and must stay ineligible until wiped.
    public let pendingRetireIssuers: Set<String>

    public init(
        activeIssuer: String? = nil,
        activeOrganisationId: String? = nil,
        spaces: [KnownSpace] = [],
        signedOutSpaceKeys: Set<String> = [],
        knownIssuers: Set<String> = [],
        pendingRetireIssuers: Set<String> = []
    ) {
        self.activeIssuer = activeIssuer
        self.activeOrganisationId = activeOrganisationId
        self.spaces = spaces
        self.signedOutSpaceKeys = signedOutSpaceKeys
        self.knownIssuers = knownIssuers
        self.pendingRetireIssuers = pendingRetireIssuers
    }

    public func updating(
        activeIssuer: String?? = nil,
        activeOrganisationId: String?? = nil,
        spaces: [KnownSpace]? = nil,
        signedOutSpaceKeys: Set<String>? = nil,
        knownIssuers: Set<String>? = nil,
        pendingRetireIssuers: Set<String>? = nil
    ) -> KnownSpaceDirectory {
        KnownSpaceDirectory(
            activeIssuer: activeIssuer ?? self.activeIssuer,
            activeOrganisationId: activeOrganisationId ?? self.activeOrganisationId,
            spaces: spaces ?? self.spaces,
            signedOutSpaceKeys: signedOutSpaceKeys ?? self.signedOutSpaceKeys,
            knownIssuers: knownIssuers ?? self.knownIssuers,
            pendingRetireIssuers: pendingRetireIssuers ?? self.pendingRetireIssuers
        )
    }
}

/// Result of reading the local space directory without flattening transient storage failures.
public enum KnownSpaceDirectoryLoad: Equatable, Sendable {
    case loaded(KnownSpaceDirectory)
    case absent
    case transientFailure(MultiIssuerStoreFailure)
}

/// Deterministic space ordering for the Space Rail and workspace switcher:
/// Community first (`isDefaultCommunity` or `slug == "community"`), then all other spaces sorted
/// deterministically by display name, slug, and organisation ID.
public func orderKnownSpaces(_ spaces: [KnownSpace], loopback: LoopbackPolicy = .admitForDevelopment) -> [KnownSpace] {
    var deduped: [String: KnownSpace] = [:]
    deduped.reserveCapacity(spaces.count)
    for space in spaces {
        guard let key = space.spaceKey(loopback: loopback) else { continue }
        deduped[key] = space
    }
    return deduped.values.sorted { lhs, rhs in
        if lhs.isCommunity != rhs.isCommunity { return lhs.isCommunity && !rhs.isCommunity }
        let lhsName = lhs.name.lowercased()
        let rhsName = rhs.name.lowercased()
        if lhsName != rhsName { return lhsName < rhsName }
        let lhsSlug = lhs.slug.lowercased()
        let rhsSlug = rhs.slug.lowercased()
        if lhsSlug != rhsSlug { return lhsSlug < rhsSlug }
        return lhs.organisationId < rhs.organisationId
    }
}

/// Canonical issuer normalization and deterministic SHA-256 base64url key derivation for per-issuer
/// OIDC Keychain storage, matching `KeychainSessionVault.accountName(_:)` and aligned with
/// `IssuerAdmission` strict grammar.
public enum OidcIssuerKey {
    /// Canonicalizes an OIDC issuer URL: lowercase trimmed scheme + host + non-default port +
    /// normalized `/realms/<slug>` path without trailing slash, query, fragment, userinfo,
    /// percent-encoding, or traversal segments.
    public static func canonicalize(
        _ rawIssuer: String,
        loopback: LoopbackPolicy = .refuse
    ) throws(MultiIssuerStoreFailure) -> String {
        let trimmed = rawIssuer.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf8.count <= 2048 else {
            throw .invalidIssuer
        }
        guard trimmed.utf8.allSatisfy({ $0 > 32 && $0 < 127 && $0 != 92 }) else {
            throw .invalidIssuer
        }
        guard !trimmed.contains("@"), !trimmed.contains("?"), !trimmed.contains("#"), !trimmed.contains("%") else {
            throw .invalidIssuer
        }
        guard let schemeSeparator = trimmed.range(of: "://") else {
            throw .invalidIssuer
        }
        let scheme = String(trimmed[..<schemeSeparator.lowerBound]).lowercased()
        guard scheme == "https" || scheme == "http" else {
            throw .invalidIssuer
        }
        let remainder = trimmed[schemeSeparator.upperBound...]
        guard let pathStart = remainder.firstIndex(of: "/") else {
            throw .invalidIssuer
        }
        let rawAuthority = String(remainder[..<pathStart])
        let rawPath = String(remainder[pathStart...])
        guard !rawAuthority.isEmpty else {
            throw .invalidIssuer
        }

        let host: String
        let explicitPort: Int?
        if let colonIndex = rawAuthority.firstIndex(of: ":") {
            let rawHost = String(rawAuthority[..<colonIndex])
            let rawPort = String(rawAuthority[rawAuthority.index(after: colonIndex)...])
            // Reject empty port (`https://host:/...`), multiple colons, leading zero, or non-digits.
            guard !rawHost.isEmpty, !rawPort.contains(":"),
                  (1...5).contains(rawPort.utf8.count),
                  rawPort.utf8.first != 48,
                  rawPort.utf8.allSatisfy({ (48...57).contains($0) }),
                  let parsedPort = Int(rawPort),
                  (1...65_535).contains(parsedPort) else {
                throw .invalidIssuer
            }
            host = rawHost.lowercased()
            explicitPort = parsedPort
        } else {
            host = rawAuthority.lowercased()
            explicitPort = nil
        }

        let portSegment: String
        if scheme == "https" {
            if let explicitPort, explicitPort != 443 {
                portSegment = ":\(explicitPort)"
            } else {
                portSegment = ""
            }
            // Validate the full normalized origin (including any non-443 port) against IssuerAdmission
            // so OidcIssuerKey never accepts an origin that IssuerAdmission would reject.
            do {
                try IssuerAdmission.validateOrigin("https://\(host)\(portSegment)", loopback: loopback)
            } catch {
                throw .invalidIssuer
            }
        } else {
            guard loopback == .admitForDevelopment, let explicitPort else { throw .invalidIssuer }
            do {
                try IssuerAdmission.validateOrigin("http://\(host):\(explicitPort)", loopback: loopback)
            } catch {
                throw .invalidIssuer
            }
            portSegment = ":\(explicitPort)"
        }

        guard rawPath.hasPrefix("/"), !rawPath.contains("//") else {
            throw .invalidIssuer
        }
        let segments = rawPath.split(separator: "/", omittingEmptySubsequences: false)
        guard !segments.contains(where: { $0 == "." || $0 == ".." }) else {
            throw .invalidIssuer
        }
        var normalizedPath = rawPath
        while normalizedPath.count > 1 && normalizedPath.hasSuffix("/") {
            normalizedPath.removeLast()
        }
        guard normalizedPath.hasPrefix("/realms/") else {
            throw .invalidIssuer
        }
        let realm = String(normalizedPath.dropFirst("/realms/".count))
        guard !realm.contains("/"), TrustPolicy.canonicalSlug(realm) else {
            throw .invalidIssuer
        }
        return "\(scheme)://\(host)\(portSegment)\(normalizedPath)"
    }

    /// `base64url(SHA256(canonicalIssuer.utf8))`, matching `KeychainSessionVault.accountName(_:)`.
    public static func accountName(
        _ rawIssuer: String,
        loopback: LoopbackPolicy = .refuse
    ) throws(MultiIssuerStoreFailure) -> String {
        let canonical = try canonicalize(rawIssuer, loopback: loopback)
        return accountNameForCanonical(canonical)
    }

    static func accountNameForCanonical(_ canonical: String) -> String {
        IssuerVaultEntry.base64url(Data(SHA256.hash(data: Data(canonical.utf8))))
    }
}

/// Per-issuer OIDC session store (`F7`). Each issuer's grant lives under its own device-bound
/// Keychain account; signing into or retiring one issuer never touches sibling issuers.
public protocol MultiIssuerTokenStore: Sendable {
    /// Performs a one-time idempotent crash-safe migration from legacy single-issuer storage.
    func migrateLegacyIfNeeded() throws(MultiIssuerStoreFailure)

    /// Loads the serialized grant envelope for `issuer`, or `nil` if absent.
    func load(issuer: String) throws(MultiIssuerStoreFailure) -> Data?

    /// Saves `data` bound to `issuer` without altering the active-issuer pointer.
    func save(issuer: String, data: Data) throws(MultiIssuerStoreFailure)

    /// Transactionally saves `data` for `issuer` and activates `issuer` as the active issuer.
    /// Rolls back both the grant and directory pointer on failure; throws `.rollbackUnconfirmed`
    /// if rollback cannot be confirmed so callers can fence the issuer into `pendingRetireIssuers`.
    func saveAndActivate(issuer: String, data: Data) throws(MultiIssuerStoreFailure)

    /// Destroys only `issuer`'s stored grant without touching sibling issuers.
    func wipe(issuer: String) throws(MultiIssuerStoreFailure)

    /// Destroys every stored per-issuer grant, known-space directory, and legacy item.
    func wipeAll() throws(MultiIssuerStoreFailure)

    /// True if a stored grant exists for `issuer`.
    func hasStoredGrant(issuer: String) -> Bool

    /// True if ANY per-issuer grant item exists in storage (even if the directory is absent/corrupt).
    func hasAnyStoredGrant() -> Bool

    /// Returns the active-issuer pointer from the local space directory, if any.
    func activeIssuer() -> String?

    /// Updates the active-issuer pointer without altering stored grants. Clears `activeOrganisationId`
    /// whenever `activeIssuer` changes.
    func setActiveIssuer(_ issuer: String?) throws(MultiIssuerStoreFailure)

    /// Atomically restores both `activeIssuer` and `activeOrganisationId` (used to roll back a
    /// rejected/superseded issuer switch without losing the previous issuer's active organisation).
    func restoreActivePointer(activeIssuer: String?, activeOrganisationId: String?) throws(MultiIssuerStoreFailure)

    /// Loads the non-authoritative local space directory (returns empty directory when absent/unreadable).
    func loadKnownSpaces() -> KnownSpaceDirectory

    /// Loads the non-authoritative local space directory while distinguishing `.absent` from `.transientFailure`.
    func loadKnownSpacesChecked() -> KnownSpaceDirectoryLoad

    /// Persists the non-authoritative local space directory, enforcing consistent read/write bounds
    /// while preserving an independent complete `knownIssuers` inventory.
    func saveKnownSpaces(_ directory: KnownSpaceDirectory) throws(MultiIssuerStoreFailure)

    /// Persists non-authoritative space metadata while preserving the store-owned `activeIssuer`
    /// and `pendingRetireIssuers` (single-writer invariant for `activeIssuer`).
    func updateKnownSpacesMetadata(
        spaces: [KnownSpace],
        signedOutSpaceKeys: Set<String>,
        knownIssuers: Set<String>,
        activeOrganisationId: String?,
        forIssuer issuer: String?
    ) throws(MultiIssuerStoreFailure)

    /// Durably records the set of canonical issuers whose local wipe failed so relaunches keep them fenced.
    func setPendingRetireIssuers(_ issuers: Set<String>) throws(MultiIssuerStoreFailure)

    /// Loads durable pending-retire issuers from BOTH the independent pending-retire slot and the
    /// space directory so a failing directory write can never drop a retirement fence across relaunches.
    func loadPendingRetireIssuers() -> Set<String>

    /// Returns the set of canonical issuers currently known to have stored grants.
    func storedIssuers() -> Set<String>
}

// MARK: - Strict JSON Codecs (Envelope + KnownSpaceDirectory)

struct OidcEnvelope: Codable, Equatable, Sendable {
    let version: Int
    let issuer: String
    let state: Data
}

enum OidcEnvelopeCodec {
    static func decode(_ data: Data) throws(MultiIssuerStoreFailure) -> OidcEnvelope {
        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              Set(object.keys) == ["version", "issuer", "state"],
              let version = object["version"] as? Int, version == 1,
              let issuer = object["issuer"] as? String, !issuer.isEmpty,
              let envelope = try? JSONDecoder().decode(OidcEnvelope.self, from: data),
              envelope.version == 1, envelope.issuer == issuer else {
            throw .invalidEnvelope
        }
        return envelope
    }

    static func extractIssuer(_ data: Data) -> String? {
        try? decode(data).issuer
    }
}

enum KnownSpaceDirectoryCodec {
    private static let allowedRootKeys: Set<String> = [
        "version", "activeIssuer", "activeOrganisationId", "spaces", "signedOutSpaceKeys",
        "knownIssuers", "pendingRetireIssuers",
    ]
    private static let allowedSpaceKeys: Set<String> = [
        "organisationId", "slug", "name", "issuer", "realm",
        "isDefaultCommunity", "lastKnownUnreadCount", "needsReauth",
    ]

    static func encode(_ directory: KnownSpaceDirectory, loopback: LoopbackPolicy) throws(MultiIssuerStoreFailure) -> Data {
        let activeIssuer: String?
        if let raw = directory.activeIssuer {
            activeIssuer = try OidcIssuerKey.canonicalize(raw, loopback: loopback)
        } else {
            activeIssuer = nil
        }

        let orderedSpaces = Array(orderKnownSpaces(directory.spaces, loopback: loopback).prefix(KnownSpaceDirectory.maxKnownSpaces))
        var canonicalIssuers = Set<String>()
        if let activeIssuer { canonicalIssuers.insert(activeIssuer) }
        for raw in directory.knownIssuers {
            if let canonical = try? OidcIssuerKey.canonicalize(raw, loopback: loopback) {
                canonicalIssuers.insert(canonical)
            }
        }
        for space in orderedSpaces {
            if let canonical = space.canonicalIssuer(loopback: loopback) {
                canonicalIssuers.insert(canonical)
            }
        }
        let boundedIssuers = Array(canonicalIssuers.sorted().prefix(KnownSpaceDirectory.maxKnownIssuers))
        let boundedSignedOut = Array(directory.signedOutSpaceKeys.sorted().prefix(KnownSpaceDirectory.maxSignedOutSpaceKeys))
        var canonicalPendingRetire = Set<String>()
        for raw in directory.pendingRetireIssuers {
            if let canonical = try? OidcIssuerKey.canonicalize(raw, loopback: loopback) {
                canonicalPendingRetire.insert(canonical)
            }
        }
        let boundedPendingRetire = Array(canonicalPendingRetire.sorted().prefix(KnownSpaceDirectory.maxKnownIssuers))

        var root: [String: Any] = [
            "version": 1,
            "spaces": orderedSpaces.compactMap { space -> [String: Any]? in
                guard let canonical = space.canonicalIssuer(loopback: loopback) else { return nil }
                return [
                    "organisationId": space.organisationId,
                    "slug": space.slug,
                    "name": space.name,
                    "issuer": canonical,
                    "realm": space.realm,
                    "isDefaultCommunity": space.isDefaultCommunity,
                    "lastKnownUnreadCount": max(0, space.lastKnownUnreadCount),
                    "needsReauth": space.needsReauth,
                ]
            },
            "signedOutSpaceKeys": boundedSignedOut,
            "knownIssuers": boundedIssuers,
            "pendingRetireIssuers": boundedPendingRetire,
        ]
        if let activeIssuer {
            root["activeIssuer"] = activeIssuer
        }
        if let activeOrg = directory.activeOrganisationId, !activeOrg.isEmpty {
            root["activeOrganisationId"] = activeOrg
        }
        guard JSONSerialization.isValidJSONObject(root),
              let data = try? JSONSerialization.data(withJSONObject: root, options: [.sortedKeys]) else {
            throw .invalidEnvelope
        }
        return data
    }

    static func decode(_ data: Data, loopback: LoopbackPolicy) throws(MultiIssuerStoreFailure) -> KnownSpaceDirectory {
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              Set(root.keys).isSubset(of: allowedRootKeys),
              let version = root["version"] as? Int, version == 1 else {
            throw .invalidEnvelope
        }

        let activeIssuer: String?
        if let rawActive = root["activeIssuer"] as? String {
            activeIssuer = try? OidcIssuerKey.canonicalize(rawActive, loopback: loopback)
        } else {
            activeIssuer = nil
        }

        let activeOrganisationId: String?
        if let rawOrg = root["activeOrganisationId"] as? String, !rawOrg.isEmpty, activeIssuer != nil {
            activeOrganisationId = rawOrg
        } else {
            activeOrganisationId = nil
        }

        var decodedSpaces: [KnownSpace] = []
        if let rawSpaces = root["spaces"] as? [Any] {
            for item in rawSpaces {
                guard let dict = item as? [String: Any],
                      Set(dict.keys).isSubset(of: allowedSpaceKeys),
                      let orgId = dict["organisationId"] as? String, !orgId.isEmpty,
                      let slug = dict["slug"] as? String, !slug.isEmpty,
                      let name = dict["name"] as? String, !name.isEmpty,
                      let rawIssuer = dict["issuer"] as? String,
                      let canonical = try? OidcIssuerKey.canonicalize(rawIssuer, loopback: loopback),
                      let realm = dict["realm"] as? String, !realm.isEmpty else {
                    // Fail-closed per entry without discarding healthy sibling entries.
                    continue
                }
                let isDefaultCommunity = (dict["isDefaultCommunity"] as? Bool) ?? false
                let unread = max(0, (dict["lastKnownUnreadCount"] as? Int) ?? 0)
                let needsReauth = (dict["needsReauth"] as? Bool) ?? false
                decodedSpaces.append(KnownSpace(
                    organisationId: orgId,
                    slug: slug,
                    name: name,
                    issuer: canonical,
                    realm: realm,
                    isDefaultCommunity: isDefaultCommunity,
                    lastKnownUnreadCount: unread,
                    needsReauth: needsReauth
                ))
            }
        }
        let orderedSpaces = Array(orderKnownSpaces(decodedSpaces, loopback: loopback).prefix(KnownSpaceDirectory.maxKnownSpaces))

        var signedOutKeys = Set<String>()
        if let rawSignedOut = root["signedOutSpaceKeys"] as? [Any] {
            for item in rawSignedOut where signedOutKeys.count < KnownSpaceDirectory.maxSignedOutSpaceKeys {
                if let key = item as? String, key.contains("|") {
                    signedOutKeys.insert(key)
                }
            }
        }

        var knownIssuers = Set<String>()
        if let rawIssuers = root["knownIssuers"] as? [Any] {
            for item in rawIssuers where knownIssuers.count < KnownSpaceDirectory.maxKnownIssuers {
                if let raw = item as? String,
                   let canonical = try? OidcIssuerKey.canonicalize(raw, loopback: loopback) {
                    knownIssuers.insert(canonical)
                }
            }
        }
        if let activeIssuer { knownIssuers.insert(activeIssuer) }
        for space in orderedSpaces {
            if let canonical = space.canonicalIssuer(loopback: loopback) {
                knownIssuers.insert(canonical)
            }
        }
        let boundedIssuers = Set(knownIssuers.sorted().prefix(KnownSpaceDirectory.maxKnownIssuers))

        var pendingRetire = Set<String>()
        if let rawPending = root["pendingRetireIssuers"] as? [Any] {
            for item in rawPending where pendingRetire.count < KnownSpaceDirectory.maxKnownIssuers {
                if let raw = item as? String,
                   let canonical = try? OidcIssuerKey.canonicalize(raw, loopback: loopback) {
                    pendingRetire.insert(canonical)
                }
            }
        }

        return KnownSpaceDirectory(
            activeIssuer: activeIssuer,
            activeOrganisationId: activeOrganisationId,
            spaces: orderedSpaces,
            signedOutSpaceKeys: signedOutKeys,
            knownIssuers: boundedIssuers,
            pendingRetireIssuers: pendingRetire
        )
    }
}

// MARK: - Keychain Multi-Issuer Token Store

private extension NSLock {
    func withTypedLock<T, E: Error>(_ body: () throws(E) -> T) throws(E) -> T {
        lock()
        defer { unlock() }
        return try body()
    }
}

/// Device-bound Keychain multi-issuer OIDC session store (`F7`).
///
/// Uses service `"io.kodera.app.session.issuers"` with `kSecAttrSynchronizable = kCFBooleanFalse`,
/// `kSecUseDataProtectionKeychain = true`, and `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`.
public final class KeychainMultiIssuerTokenStore: MultiIssuerTokenStore, @unchecked Sendable {
    public static let service = "io.kodera.app.session.issuers"
    public static let directoryAccount = "known-spaces"
    public static let pendingRetireAccount = "pending-retire-issuers"
    static let issuerAccountPrefix = "issuer-"

    private let item: @Sendable (String) -> any TokenStore
    private let listAccounts: @Sendable () throws(TokenStoreFailure) -> [String]
    private let wipeAllItems: @Sendable () throws(TokenStoreFailure) -> Void
    private let legacyStore: (any TokenStore)?
    private let loopback: LoopbackPolicy
    private let lock: NSLock
    private static let sharedKeychainGate = NSLock()

    public init(
        legacyStore: (any TokenStore)? = KeychainTokenStore(),
        loopback: LoopbackPolicy = .refuse
    ) {
        self.item = { KeychainTokenStore(service: Self.service, account: $0) }
        self.listAccounts = { () throws(TokenStoreFailure) -> [String] in
            try KeychainTokenStore.accounts(in: Self.service)
        }
        self.wipeAllItems = { () throws(TokenStoreFailure) -> Void in
            try KeychainTokenStore.wipeService(Self.service)
        }
        self.legacyStore = legacyStore
        self.loopback = loopback
        self.lock = Self.sharedKeychainGate
    }

    /// Hosted tests and fault-injection seam.
    public init(
        item: @escaping @Sendable (String) -> any TokenStore,
        listAccounts: @escaping @Sendable () throws(TokenStoreFailure) -> [String],
        wipeAllItems: @escaping @Sendable () throws(TokenStoreFailure) -> Void,
        legacyStore: (any TokenStore)? = nil,
        loopback: LoopbackPolicy = .refuse
    ) {
        self.item = item
        self.listAccounts = listAccounts
        self.wipeAllItems = wipeAllItems
        self.legacyStore = legacyStore
        self.loopback = loopback
        self.lock = NSLock()
    }

    private func issuerAccountKey(_ canonical: String) -> String {
        Self.issuerAccountPrefix + OidcIssuerKey.accountNameForCanonical(canonical)
    }

    public func migrateLegacyIfNeeded() throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            guard let legacyStore else { return }
            let legacyBytes: Data?
            do throws(TokenStoreFailure) {
                legacyBytes = try legacyStore.load()
            } catch {
                let failure = MultiIssuerStoreFailure.fromKeychain(error)
                if failure.isTransient { throw failure }
                // Crash-window orphan recovery: if per-issuer entries already exist and legacy is
                // permanently undecodable, dispose of ONLY the orphaned legacy copy.
                if hasAnyStoredGrantLocked() {
                    try? legacyStore.wipe()
                    return
                }
                throw failure
            }
            guard let legacyBytes else { return }
            let canonical: String
            do throws(MultiIssuerStoreFailure) {
                let decoded = try OidcEnvelopeCodec.decode(legacyBytes)
                canonical = try OidcIssuerKey.canonicalize(decoded.issuer, loopback: loopback)
            } catch {
                // Permanently corrupt/uncanonicalizable legacy item: wipe ONLY the corrupt legacy copy
                // so launch does not loop forever on every start.
                try? legacyStore.wipe()
                return
            }
            let targetStore = item(issuerAccountKey(canonical))

            let targetAlreadyValid: Bool
            do throws(TokenStoreFailure) {
                if let existingBytes = try targetStore.load(),
                   let existingEnvelope = try? OidcEnvelopeCodec.decode(existingBytes),
                   (try? OidcIssuerKey.canonicalize(existingEnvelope.issuer, loopback: loopback)) == canonical {
                    targetAlreadyValid = true
                } else {
                    targetAlreadyValid = false
                }
            } catch {
                let failure = MultiIssuerStoreFailure.fromKeychain(error)
                if failure.isTransient { throw failure }
                targetAlreadyValid = false
            }

            if !targetAlreadyValid {
                // Write replacement and read back + decode typed envelope (verifying `state: Data`)
                // BEFORE retiring legacy!
                do throws(TokenStoreFailure) {
                    try targetStore.save(legacyBytes)
                    guard let verified = try targetStore.load(),
                          verified == legacyBytes,
                          let verifiedEnvelope = try? OidcEnvelopeCodec.decode(verified),
                          (try? OidcIssuerKey.canonicalize(verifiedEnvelope.issuer, loopback: loopback)) == canonical else {
                        throw .keychain(errSecVerifyFailed)
                    }
                } catch {
                    if case .keychain(errSecVerifyFailed) = error {
                        throw .verificationFailed
                    }
                    throw MultiIssuerStoreFailure.fromKeychain(error)
                }
            }

            // Update directory active pointer & inventory BEFORE retiring legacy!
            let currentDir = try loadDirectoryOrEmptyPropagatingTransientLocked()
            let nextDir = currentDir.updating(
                activeIssuer: .some(currentDir.activeIssuer ?? canonical),
                knownIssuers: currentDir.knownIssuers.union([canonical])
            )
            if nextDir != currentDir {
                try saveDirectoryLocked(nextDir)
            }

            // Only wipe legacy once replacement is verified and pointer is durable.
            do throws(TokenStoreFailure) {
                try legacyStore.wipe()
            } catch {
                throw MultiIssuerStoreFailure.fromKeychain(error)
            }
        }
    }

    public func load(issuer: String) throws(MultiIssuerStoreFailure) -> Data? {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let canonical = try OidcIssuerKey.canonicalize(issuer, loopback: loopback)
            let data: Data?
            do throws(TokenStoreFailure) {
                data = try item(issuerAccountKey(canonical)).load()
            } catch {
                throw MultiIssuerStoreFailure.fromKeychain(error)
            }
            guard let data else { return nil }
            guard let envelopeIssuer = OidcEnvelopeCodec.extractIssuer(data),
                  (try? OidcIssuerKey.canonicalize(envelopeIssuer, loopback: loopback)) == canonical else {
                throw .invalidEnvelope
            }
            return data
        }
    }

    public func save(issuer: String, data: Data) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let canonical = try OidcIssuerKey.canonicalize(issuer, loopback: loopback)
            guard let envelopeIssuer = OidcEnvelopeCodec.extractIssuer(data),
                  (try? OidcIssuerKey.canonicalize(envelopeIssuer, loopback: loopback)) == canonical else {
                throw .invalidEnvelope
            }
            do throws(TokenStoreFailure) {
                try item(issuerAccountKey(canonical)).save(data)
            } catch {
                throw MultiIssuerStoreFailure.fromKeychain(error)
            }
            let currentDir = try loadDirectoryOrEmptyPropagatingTransientLocked()
            if !currentDir.knownIssuers.contains(canonical) {
                try saveDirectoryLocked(currentDir.updating(knownIssuers: currentDir.knownIssuers.union([canonical])))
            }
        }
    }

    public func saveAndActivate(issuer: String, data: Data) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let canonical = try OidcIssuerKey.canonicalize(issuer, loopback: loopback)
            guard let envelopeIssuer = OidcEnvelopeCodec.extractIssuer(data),
                  (try? OidcIssuerKey.canonicalize(envelopeIssuer, loopback: loopback)) == canonical else {
                throw .invalidEnvelope
            }
            // Fail before touching the grant item if known-spaces is transiently unreadable.
            let currentDir = try loadDirectoryOrEmptyPropagatingTransientLocked()
            let grantStore = item(issuerAccountKey(canonical))
            let dirStore = item(Self.directoryAccount)

            let previousGrant: Data?
            do throws(TokenStoreFailure) {
                previousGrant = try grantStore.load()
            } catch {
                throw MultiIssuerStoreFailure.fromKeychain(error)
            }
            let previousDirectoryRaw: Data?
            do throws(TokenStoreFailure) {
                previousDirectoryRaw = try dirStore.load()
            } catch {
                throw MultiIssuerStoreFailure.fromKeychain(error)
            }

            var directoryWriteAttempted = false
            do throws(MultiIssuerStoreFailure) {
                do throws(TokenStoreFailure) {
                    try grantStore.save(data)
                } catch {
                    throw MultiIssuerStoreFailure.fromKeychain(error)
                }
                let nextActiveOrg: String? = (currentDir.activeIssuer == canonical) ? currentDir.activeOrganisationId : nil
                let nextDir = currentDir.updating(
                    activeIssuer: .some(canonical),
                    activeOrganisationId: .some(nextActiveOrg),
                    knownIssuers: currentDir.knownIssuers.union([canonical])
                )
                directoryWriteAttempted = true
                try saveDirectoryLocked(nextDir)
            } catch {
                var rollbackConfirmed = true
                var rollbackStatus: OSStatus = errSecIO
                if let previousGrant {
                    do throws(TokenStoreFailure) {
                        try grantStore.save(previousGrant)
                    } catch {
                        rollbackConfirmed = false
                        if case let .keychain(s) = error { rollbackStatus = s }
                    }
                } else {
                    do throws(TokenStoreFailure) {
                        try grantStore.wipe()
                    } catch {
                        rollbackConfirmed = false
                        if case let .keychain(s) = error { rollbackStatus = s }
                    }
                }
                if directoryWriteAttempted {
                    let currentDirRaw = try? dirStore.load()
                    if currentDirRaw != previousDirectoryRaw {
                        if let previousDirectoryRaw {
                            do throws(TokenStoreFailure) {
                                try dirStore.save(previousDirectoryRaw)
                            } catch {
                                rollbackConfirmed = false
                                if case let .keychain(s) = error { rollbackStatus = s }
                            }
                        } else {
                            do throws(TokenStoreFailure) {
                                try dirStore.wipe()
                            } catch {
                                rollbackConfirmed = false
                                if case let .keychain(s) = error { rollbackStatus = s }
                            }
                        }
                    }
                }
                if !rollbackConfirmed {
                    // Durably fence `canonical` into the independent pending-retire slot BEFORE
                    // throwing so even a broken directory item + immediate crash cannot resurrect it.
                    let existingPending = loadPendingRetireIssuersLocked()
                    saveIndependentPendingRetireBestEffortLocked(existingPending.union([canonical]))
                    throw .rollbackUnconfirmed(rollbackStatus)
                }
                throw error
            }
        }
    }

    public func wipe(issuer: String) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let canonical = try OidcIssuerKey.canonicalize(issuer, loopback: loopback)
            var firstFailure: MultiIssuerStoreFailure?
            do throws(TokenStoreFailure) {
                try item(issuerAccountKey(canonical)).wipe()
            } catch {
                firstFailure = MultiIssuerStoreFailure.fromKeychain(error)
            }
            do throws(MultiIssuerStoreFailure) {
                let currentDir = try loadDirectoryOrEmptyPropagatingTransientLocked()
                let clearActive = currentDir.activeIssuer == canonical
                let nextDir = currentDir.updating(
                    activeIssuer: clearActive ? .some(nil) : nil,
                    activeOrganisationId: clearActive ? .some(nil) : nil,
                    knownIssuers: currentDir.knownIssuers.subtracting([canonical])
                )
                if nextDir != currentDir {
                    try saveDirectoryLocked(nextDir)
                }
            } catch {
                if firstFailure == nil { firstFailure = error }
            }
            if let firstFailure { throw firstFailure }
        }
    }

    public func wipeAll() throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            var firstFailure: MultiIssuerStoreFailure?
            do throws(TokenStoreFailure) {
                try wipeAllItems()
            } catch {
                firstFailure = MultiIssuerStoreFailure.fromKeychain(error)
            }
            if let legacyStore {
                do throws(TokenStoreFailure) {
                    try legacyStore.wipe()
                } catch {
                    if firstFailure == nil {
                        firstFailure = MultiIssuerStoreFailure.fromKeychain(error)
                    }
                }
            }
            if let firstFailure { throw firstFailure }
        }
    }

    public func hasStoredGrant(issuer: String) -> Bool {
        lock.withLock {
            guard let canonical = try? OidcIssuerKey.canonicalize(issuer, loopback: loopback) else { return false }
            return (try? item(issuerAccountKey(canonical)).load()) != nil
        }
    }

    public func hasAnyStoredGrant() -> Bool {
        lock.withLock { hasAnyStoredGrantLocked() }
    }

    public func activeIssuer() -> String? {
        lock.withLock {
            if case let .loaded(dir) = loadKnownSpacesCheckedLocked() {
                return dir.activeIssuer
            }
            return nil
        }
    }

    public func setActiveIssuer(_ issuer: String?) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let canonical: String?
            if let issuer {
                canonical = try OidcIssuerKey.canonicalize(issuer, loopback: loopback)
            } else {
                canonical = nil
            }
            let currentDir = try loadDirectoryOrEmptyPropagatingTransientLocked()
            let nextOrgId: String? = (currentDir.activeIssuer == canonical) ? currentDir.activeOrganisationId : nil
            let nextIssuers = canonical.map { currentDir.knownIssuers.union([$0]) } ?? currentDir.knownIssuers
            let nextDir = currentDir.updating(
                activeIssuer: .some(canonical),
                activeOrganisationId: .some(nextOrgId),
                knownIssuers: nextIssuers
            )
            try saveDirectoryLocked(nextDir)
        }
    }

    public func restoreActivePointer(
        activeIssuer: String?,
        activeOrganisationId: String?
    ) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let canonical: String?
            if let activeIssuer {
                canonical = try OidcIssuerKey.canonicalize(activeIssuer, loopback: loopback)
            } else {
                canonical = nil
            }
            let currentDir = try loadDirectoryOrEmptyPropagatingTransientLocked()
            let nextIssuers = canonical.map { currentDir.knownIssuers.union([$0]) } ?? currentDir.knownIssuers
            let nextDir = currentDir.updating(
                activeIssuer: .some(canonical),
                activeOrganisationId: .some(canonical != nil ? activeOrganisationId : nil),
                knownIssuers: nextIssuers
            )
            try saveDirectoryLocked(nextDir)
        }
    }

    public func loadKnownSpaces() -> KnownSpaceDirectory {
        lock.withLock {
            if case let .loaded(dir) = loadKnownSpacesCheckedLocked() {
                return dir
            }
            return KnownSpaceDirectory()
        }
    }

    public func loadKnownSpacesChecked() -> KnownSpaceDirectoryLoad {
        lock.withLock { loadKnownSpacesCheckedLocked() }
    }

    public func saveKnownSpaces(_ directory: KnownSpaceDirectory) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let currentStored = storedIssuersLocked()
            var mergedIssuers = directory.knownIssuers
            // Transactionally preserve existing knownIssuers that still have stored grants.
            for stored in currentStored {
                mergedIssuers.insert(stored)
            }
            let existingPending = (try? loadDirectoryOrEmptyPropagatingTransientLocked().pendingRetireIssuers) ?? []
            try saveDirectoryLocked(directory.updating(
                knownIssuers: mergedIssuers,
                pendingRetireIssuers: directory.pendingRetireIssuers.union(existingPending)
            ))
        }
    }

    public func updateKnownSpacesMetadata(
        spaces: [KnownSpace],
        signedOutSpaceKeys: Set<String>,
        knownIssuers: Set<String>,
        activeOrganisationId: String?,
        forIssuer issuer: String?
    ) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let currentDir = try loadDirectoryOrEmptyPropagatingTransientLocked()
            let currentStored = storedIssuersLocked()
            var mergedIssuers = knownIssuers
            for stored in currentStored { mergedIssuers.insert(stored) }
            let canonicalForIssuer = issuer.flatMap { try? OidcIssuerKey.canonicalize($0, loopback: loopback) }
            let nextActiveOrg: String?
            if let canonicalForIssuer, currentDir.activeIssuer == canonicalForIssuer {
                nextActiveOrg = activeOrganisationId
            } else {
                nextActiveOrg = currentDir.activeOrganisationId
            }
            // Single-writer invariant: ALWAYS preserve stored `activeIssuer` and `pendingRetireIssuers`.
            let nextDir = currentDir.updating(
                activeOrganisationId: .some(nextActiveOrg),
                spaces: spaces,
                signedOutSpaceKeys: signedOutSpaceKeys,
                knownIssuers: mergedIssuers
            )
            try saveDirectoryLocked(nextDir)
        }
    }

    public func setPendingRetireIssuers(_ issuers: Set<String>) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            var canonicalSet = Set<String>()
            for raw in issuers {
                if let canonical = try? OidcIssuerKey.canonicalize(raw, loopback: loopback) {
                    canonicalSet.insert(canonical)
                }
            }
            var firstFailure: MultiIssuerStoreFailure?
            // 1. Write the independent pending-retire slot FIRST so a broken `known-spaces`
            //    directory item can NEVER silently drop a retirement fence across relaunches.
            do throws(MultiIssuerStoreFailure) {
                try saveIndependentPendingRetireLocked(canonicalSet)
            } catch {
                firstFailure = error
            }
            // 2. Mirror into the directory item when healthy.
            do throws(MultiIssuerStoreFailure) {
                let currentDir = try loadDirectoryOrEmptyPropagatingTransientLocked()
                if currentDir.pendingRetireIssuers != canonicalSet {
                    try saveDirectoryLocked(currentDir.updating(pendingRetireIssuers: canonicalSet))
                }
            } catch {
                if firstFailure == nil { firstFailure = error }
            }
            if let firstFailure { throw firstFailure }
        }
    }

    public func loadPendingRetireIssuers() -> Set<String> {
        lock.withLock { loadPendingRetireIssuersLocked() }
    }

    public func storedIssuers() -> Set<String> {
        lock.withLock { storedIssuersLocked() }
    }

    // MARK: Private locked helpers

    private func hasAnyStoredGrantLocked() -> Bool {
        if let accounts = try? listAccounts(),
           accounts.contains(where: { $0.hasPrefix(Self.issuerAccountPrefix) }) {
            return true
        }
        return !storedIssuersLocked().isEmpty
    }

    private func storedIssuersLocked() -> Set<String> {
        var result = Set<String>()
        if let accounts = try? listAccounts() {
            for account in accounts where account.hasPrefix(Self.issuerAccountPrefix) {
                if let data = try? item(account).load(),
                   let rawIssuer = OidcEnvelopeCodec.extractIssuer(data),
                   let canonical = try? OidcIssuerKey.canonicalize(rawIssuer, loopback: loopback),
                   issuerAccountKey(canonical) == account {
                    result.insert(canonical)
                }
            }
        }
        if case let .loaded(dir) = loadKnownSpacesCheckedLocked() {
            var candidates = dir.knownIssuers
            if let active = dir.activeIssuer { candidates.insert(active) }
            for space in dir.spaces {
                if let c = space.canonicalIssuer(loopback: loopback) { candidates.insert(c) }
            }
            for candidate in candidates where !result.contains(candidate) {
                if let data = try? item(issuerAccountKey(candidate)).load(),
                   let rawIssuer = OidcEnvelopeCodec.extractIssuer(data),
                   (try? OidcIssuerKey.canonicalize(rawIssuer, loopback: loopback)) == candidate {
                    result.insert(candidate)
                }
            }
        }
        return result
    }

    private func loadKnownSpacesCheckedLocked() -> KnownSpaceDirectoryLoad {
        let data: Data?
        do throws(TokenStoreFailure) {
            data = try item(Self.directoryAccount).load()
        } catch {
            let failure = MultiIssuerStoreFailure.fromKeychain(error)
            return failure.isTransient ? .transientFailure(failure) : .absent
        }
        guard let data else { return .absent }
        do throws(MultiIssuerStoreFailure) {
            return .loaded(try KnownSpaceDirectoryCodec.decode(data, loopback: loopback))
        } catch {
            return .absent
        }
    }

    private func loadDirectoryOrEmptyPropagatingTransientLocked() throws(MultiIssuerStoreFailure) -> KnownSpaceDirectory {
        switch loadKnownSpacesCheckedLocked() {
        case let .loaded(dir): return dir
        case .absent: return KnownSpaceDirectory()
        case let .transientFailure(error): throw error
        }
    }

    private func saveDirectoryLocked(_ directory: KnownSpaceDirectory) throws(MultiIssuerStoreFailure) {
        let encoded = try KnownSpaceDirectoryCodec.encode(directory, loopback: loopback)
        do throws(TokenStoreFailure) {
            try item(Self.directoryAccount).save(encoded)
        } catch {
            throw MultiIssuerStoreFailure.fromKeychain(error)
        }
    }

    private func loadPendingRetireIssuersLocked() -> Set<String> {
        var combined = Set<String>()
        if let raw = try? item(Self.pendingRetireAccount).load(),
           let list = try? JSONDecoder().decode([String].self, from: raw) {
            for entry in list {
                if let canonical = try? OidcIssuerKey.canonicalize(entry, loopback: loopback) {
                    combined.insert(canonical)
                }
            }
        }
        if case let .loaded(dir) = loadKnownSpacesCheckedLocked() {
            combined.formUnion(dir.pendingRetireIssuers)
        }
        return combined
    }

    private func saveIndependentPendingRetireLocked(_ issuers: Set<String>) throws(MultiIssuerStoreFailure) {
        let slot = item(Self.pendingRetireAccount)
        if issuers.isEmpty {
            do throws(TokenStoreFailure) {
                try slot.wipe()
            } catch {
                throw MultiIssuerStoreFailure.fromKeychain(error)
            }
            return
        }
        let sorted = Array(issuers.sorted().prefix(KnownSpaceDirectory.maxKnownIssuers))
        guard let encoded = try? JSONEncoder().encode(sorted) else { throw .invalidEnvelope }
        do throws(TokenStoreFailure) {
            try slot.save(encoded)
        } catch {
            throw MultiIssuerStoreFailure.fromKeychain(error)
        }
    }

    private func saveIndependentPendingRetireBestEffortLocked(_ issuers: Set<String>) {
        try? saveIndependentPendingRetireLocked(issuers)
    }
}

// MARK: - In-Memory Multi-Issuer Token Store

/// Thread-safe in-memory `MultiIssuerTokenStore` for deterministic unit and controller tests.
public final class InMemoryMultiIssuerTokenStore: MultiIssuerTokenStore, @unchecked Sendable {
    private let lock = NSLock()
    private var grants: [String: Data] = [:]
    private var directory = KnownSpaceDirectory()
    private let legacyStore: (any TokenStore)?
    private let loopback: LoopbackPolicy

    public init(
        legacyStore: (any TokenStore)? = nil,
        loopback: LoopbackPolicy = .refuse
    ) {
        self.legacyStore = legacyStore
        self.loopback = loopback
    }

    public func migrateLegacyIfNeeded() throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            guard let legacyStore else { return }
            let bytes: Data?
            do throws(TokenStoreFailure) {
                bytes = try legacyStore.load()
            } catch {
                let failure = MultiIssuerStoreFailure.fromKeychain(error)
                if failure.isTransient { throw failure }
                if !grants.isEmpty {
                    try? legacyStore.wipe()
                    return
                }
                throw failure
            }
            guard let bytes else { return }
            let canonical: String
            do throws(MultiIssuerStoreFailure) {
                let decoded = try OidcEnvelopeCodec.decode(bytes)
                canonical = try OidcIssuerKey.canonicalize(decoded.issuer, loopback: loopback)
            } catch {
                try? legacyStore.wipe()
                return
            }
            let existing = grants[canonical]
            if existing == nil || existing.flatMap({ try? OidcEnvelopeCodec.decode($0).issuer }).flatMap({
                try? OidcIssuerKey.canonicalize($0, loopback: loopback)
            }) != canonical {
                grants[canonical] = bytes
            }
            directory = directory.updating(
                activeIssuer: .some(directory.activeIssuer ?? canonical),
                knownIssuers: directory.knownIssuers.union([canonical])
            )
            do throws(TokenStoreFailure) {
                try legacyStore.wipe()
            } catch {
                throw MultiIssuerStoreFailure.fromKeychain(error)
            }
        }
    }

    public func load(issuer: String) throws(MultiIssuerStoreFailure) -> Data? {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let canonical = try OidcIssuerKey.canonicalize(issuer, loopback: loopback)
            guard let data = grants[canonical] else { return nil }
            guard let envelopeIssuer = OidcEnvelopeCodec.extractIssuer(data),
                  (try? OidcIssuerKey.canonicalize(envelopeIssuer, loopback: loopback)) == canonical else {
                throw .invalidEnvelope
            }
            return data
        }
    }

    public func save(issuer: String, data: Data) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let canonical = try OidcIssuerKey.canonicalize(issuer, loopback: loopback)
            guard let envelopeIssuer = OidcEnvelopeCodec.extractIssuer(data),
                  (try? OidcIssuerKey.canonicalize(envelopeIssuer, loopback: loopback)) == canonical else {
                throw .invalidEnvelope
            }
            grants[canonical] = data
            directory = directory.updating(knownIssuers: directory.knownIssuers.union([canonical]))
        }
    }

    public func saveAndActivate(issuer: String, data: Data) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let canonical = try OidcIssuerKey.canonicalize(issuer, loopback: loopback)
            guard let envelopeIssuer = OidcEnvelopeCodec.extractIssuer(data),
                  (try? OidcIssuerKey.canonicalize(envelopeIssuer, loopback: loopback)) == canonical else {
                throw .invalidEnvelope
            }
            let nextOrgId: String? = (directory.activeIssuer == canonical) ? directory.activeOrganisationId : nil
            grants[canonical] = data
            directory = directory.updating(
                activeIssuer: .some(canonical),
                activeOrganisationId: .some(nextOrgId),
                knownIssuers: directory.knownIssuers.union([canonical])
            )
        }
    }

    public func wipe(issuer: String) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let canonical = try OidcIssuerKey.canonicalize(issuer, loopback: loopback)
            grants.removeValue(forKey: canonical)
            let clearActive = directory.activeIssuer == canonical
            directory = directory.updating(
                activeIssuer: clearActive ? .some(nil) : nil,
                activeOrganisationId: clearActive ? .some(nil) : nil,
                knownIssuers: directory.knownIssuers.subtracting([canonical])
            )
        }
    }

    public func wipeAll() throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            grants.removeAll()
            directory = KnownSpaceDirectory()
            if let legacyStore {
                do throws(TokenStoreFailure) {
                    try legacyStore.wipe()
                } catch {
                    throw MultiIssuerStoreFailure.fromKeychain(error)
                }
            }
        }
    }

    public func hasStoredGrant(issuer: String) -> Bool {
        lock.withLock {
            guard let canonical = try? OidcIssuerKey.canonicalize(issuer, loopback: loopback) else { return false }
            return grants[canonical] != nil
        }
    }

    public func hasAnyStoredGrant() -> Bool {
        lock.withLock { !grants.isEmpty }
    }

    public func activeIssuer() -> String? {
        lock.withLock { directory.activeIssuer }
    }

    public func setActiveIssuer(_ issuer: String?) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let canonical: String?
            if let issuer {
                canonical = try OidcIssuerKey.canonicalize(issuer, loopback: loopback)
            } else {
                canonical = nil
            }
            let nextOrgId: String? = (directory.activeIssuer == canonical) ? directory.activeOrganisationId : nil
            let nextIssuers = canonical.map { directory.knownIssuers.union([$0]) } ?? directory.knownIssuers
            directory = directory.updating(
                activeIssuer: .some(canonical),
                activeOrganisationId: .some(nextOrgId),
                knownIssuers: nextIssuers
            )
        }
    }

    public func restoreActivePointer(
        activeIssuer: String?,
        activeOrganisationId: String?
    ) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let canonical: String?
            if let activeIssuer {
                canonical = try OidcIssuerKey.canonicalize(activeIssuer, loopback: loopback)
            } else {
                canonical = nil
            }
            let nextIssuers = canonical.map { directory.knownIssuers.union([$0]) } ?? directory.knownIssuers
            directory = directory.updating(
                activeIssuer: .some(canonical),
                activeOrganisationId: .some(canonical != nil ? activeOrganisationId : nil),
                knownIssuers: nextIssuers
            )
        }
    }

    public func loadKnownSpaces() -> KnownSpaceDirectory {
        lock.withLock { directory }
    }

    public func loadKnownSpacesChecked() -> KnownSpaceDirectoryLoad {
        lock.withLock { .loaded(directory) }
    }

    public func saveKnownSpaces(_ directory: KnownSpaceDirectory) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let encoded = try KnownSpaceDirectoryCodec.encode(directory, loopback: loopback)
            let decoded = try KnownSpaceDirectoryCodec.decode(encoded, loopback: loopback)
            var mergedIssuers = decoded.knownIssuers
            for key in grants.keys { mergedIssuers.insert(key) }
            let mergedPending = decoded.pendingRetireIssuers.union(self.directory.pendingRetireIssuers)
            self.directory = decoded.updating(
                knownIssuers: Set(mergedIssuers.sorted().prefix(KnownSpaceDirectory.maxKnownIssuers)),
                pendingRetireIssuers: mergedPending
            )
        }
    }

    public func updateKnownSpacesMetadata(
        spaces: [KnownSpace],
        signedOutSpaceKeys: Set<String>,
        knownIssuers: Set<String>,
        activeOrganisationId: String?,
        forIssuer issuer: String?
    ) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            let currentDir = self.directory
            var mergedIssuers = knownIssuers
            for key in grants.keys { mergedIssuers.insert(key) }
            let canonicalForIssuer = issuer.flatMap { try? OidcIssuerKey.canonicalize($0, loopback: loopback) }
            let nextActiveOrg: String?
            if let canonicalForIssuer, currentDir.activeIssuer == canonicalForIssuer {
                nextActiveOrg = activeOrganisationId
            } else {
                nextActiveOrg = currentDir.activeOrganisationId
            }
            let candidate = currentDir.updating(
                activeOrganisationId: .some(nextActiveOrg),
                spaces: spaces,
                signedOutSpaceKeys: signedOutSpaceKeys,
                knownIssuers: mergedIssuers
            )
            let encoded = try KnownSpaceDirectoryCodec.encode(candidate, loopback: loopback)
            self.directory = try KnownSpaceDirectoryCodec.decode(encoded, loopback: loopback)
        }
    }

    public func setPendingRetireIssuers(_ issuers: Set<String>) throws(MultiIssuerStoreFailure) {
        try lock.withTypedLock { () throws(MultiIssuerStoreFailure) in
            var canonicalSet = Set<String>()
            for raw in issuers {
                if let canonical = try? OidcIssuerKey.canonicalize(raw, loopback: loopback) {
                    canonicalSet.insert(canonical)
                }
            }
            self.directory = self.directory.updating(pendingRetireIssuers: canonicalSet)
        }
    }

    public func loadPendingRetireIssuers() -> Set<String> {
        lock.withLock { directory.pendingRetireIssuers }
    }

    public func storedIssuers() -> Set<String> {
        lock.withLock { Set(grants.keys) }
    }
}

// MARK: - Ordered Persistence Queue with Monotonic Revision + Sign-Out Deletion Barrier

/// Serializes `KnownSpaceDirectory` writes with monotonic revisions and a sign-out deletion barrier
/// so stale writes never overwrite newer snapshots and never resurrect persisted spaces after sign-out.
public final class KnownSpaceDirectoryPersistenceQueue: @unchecked Sendable {
    private let store: any MultiIssuerTokenStore
    private let lock = NSLock()
    private var latestRevision: UInt64 = 0
    private var barrierGeneration: UInt64 = 0
    private var tailTask: Task<Void, Never>?

    public init(store: any MultiIssuerTokenStore) {
        self.store = store
    }

    public func currentBarrierGeneration() -> UInt64 {
        lock.withLock { barrierGeneration }
    }

    /// Enqueues a directory write. Stale revisions superseded by a newer enqueue or invalidated by a
    /// sign-out deletion barrier are dropped before touching storage.
    @discardableResult
    public func enqueue(
        _ directory: KnownSpaceDirectory,
        expectedBarrier: UInt64? = nil
    ) -> Task<Bool, Never> {
        lock.withLock {
            let activeBarrier = barrierGeneration
            if let expectedBarrier, expectedBarrier != activeBarrier {
                return Task { false }
            }
            latestRevision &+= 1
            let myRevision = latestRevision
            let previous = tailTask
            let work = Task<Bool, Never> { [store, lock] in
                await previous?.value
                let shouldWrite = lock.withLock {
                    self.barrierGeneration == activeBarrier && self.latestRevision == myRevision
                }
                guard shouldWrite else { return false }
                do {
                    try store.updateKnownSpacesMetadata(
                        spaces: directory.spaces,
                        signedOutSpaceKeys: directory.signedOutSpaceKeys,
                        knownIssuers: directory.knownIssuers,
                        activeOrganisationId: directory.activeOrganisationId,
                        forIssuer: directory.activeIssuer
                    )
                    return true
                } catch {
                    return false
                }
            }
            tailTask = Task { _ = await work.value }
            return work
        }
    }

    /// Synchronously invalidates every queued/stale write and returns a barrier generation token.
    /// Call `await drainBarrier()` before wiping storage so any in-flight write finishes first.
    @discardableResult
    public func raiseSignOutDeletionBarrier() -> UInt64 {
        lock.withLock {
            barrierGeneration &+= 1
            latestRevision &+= 1
            return barrierGeneration
        }
    }

    /// Awaits completion of any write that started before `raiseSignOutDeletionBarrier()`.
    public func drainBarrier() async {
        let pending = lock.withLock { tailTask }
        await pending?.value
    }
}
