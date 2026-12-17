import Foundation
import KoderaDomain

/// Typed errors raised by `ConfidentialTrustStore` implementations.
/// Callers MUST propagate `.storage` failures instead of downgrading `.keyChanged` to `.unverifiedSigned`.
public enum ConfidentialTrustStoreError: Error, Equatable, Sendable {
    case invalidInput
    case authorityInvalidated
    case storage
}

/// Canonical `(organisationId, membershipId, ownDeviceId)` isolation scope for pinned peer master keys.
public struct ConfidentialTrustScope: Hashable, Sendable {
    public let organisationId: String
    public let membershipId: String
    public let ownDeviceId: String

    public init(
        organisationId: String,
        membershipId: String,
        ownDeviceId: String
    ) throws(ConfidentialTrustStoreError) {
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(membershipId),
              TrustPolicy.canonicalNonNilUUID(ownDeviceId) else {
            throw .invalidInput
        }
        self.organisationId = organisationId
        self.membershipId = membershipId
        self.ownDeviceId = ownDeviceId
    }

    public var storageKey: String {
        "\(organisationId):\(membershipId):\(ownDeviceId)"
    }
}

/// Durable trust pin store mapping `peerDeviceId -> masterKeyBase64` scoped strictly to
/// `(organisationId, membershipId, ownDeviceId)`.
public protocol ConfidentialTrustStore: Sendable {
    /// Reads all pinned peer master keys for `scope`.
    /// MUST throw on unreadable/corrupt storage (never silently return `[:]`).
    func pinnedMasterKeys(for scope: ConfidentialTrustScope) async throws -> [String: String]

    /// Durably pins `deviceId -> masterKeyBase64` within `scope`.
    func pin(deviceId: String, masterKeyBase64: String, scope: ConfidentialTrustScope) async throws

    /// Removes the pin for `deviceId` within `scope`.
    func unpin(deviceId: String, scope: ConfidentialTrustScope) async throws

    /// Completely wipes all pins belonging to `scope` (e.g. on self-device revocation).
    func wipeScope(_ scope: ConfidentialTrustScope) async throws

    /// Completely wipes all scopes (e.g. on sign-out, account erasure, or vault teardown).
    func wipeAll() async throws
}

/// In-memory reference implementation of `ConfidentialTrustStore` for pure `KoderaClient` unit tests.
public actor InMemoryConfidentialTrustStore: ConfidentialTrustStore {
    private var pinsByScope: [ConfidentialTrustScope: [String: String]] = [:]
    private var failNextRead = false
    private var failNextWrite = false
    private var failNextWipe = false

    public init() {}

    public func setFailureInjection(read: Bool = false, write: Bool = false, wipe: Bool = false) {
        failNextRead = read
        failNextWrite = write
        failNextWipe = wipe
    }

    public func pinnedMasterKeys(for scope: ConfidentialTrustScope) async throws -> [String: String] {
        if failNextRead {
            throw ConfidentialTrustStoreError.storage
        }
        return pinsByScope[scope] ?? [:]
    }

    public func pin(deviceId: String, masterKeyBase64: String, scope: ConfidentialTrustScope) async throws {
        if failNextWrite {
            throw ConfidentialTrustStoreError.storage
        }
        guard TrustPolicy.canonicalNonNilUUID(deviceId),
              deviceId != scope.ownDeviceId,
              ConfidentialDiscoveryVerifier.decodeCanonicalBase64(masterKeyBase64, exactBytes: 32) != nil else {
            throw ConfidentialTrustStoreError.invalidInput
        }
        var existing = pinsByScope[scope] ?? [:]
        existing[deviceId] = masterKeyBase64
        pinsByScope[scope] = existing
    }

    public func unpin(deviceId: String, scope: ConfidentialTrustScope) async throws {
        if failNextWrite {
            throw ConfidentialTrustStoreError.storage
        }
        guard TrustPolicy.canonicalNonNilUUID(deviceId) else {
            throw ConfidentialTrustStoreError.invalidInput
        }
        pinsByScope[scope]?[deviceId] = nil
        if pinsByScope[scope]?.isEmpty == true {
            pinsByScope.removeValue(forKey: scope)
        }
    }

    public func wipeScope(_ scope: ConfidentialTrustScope) async throws {
        if failNextWipe {
            throw ConfidentialTrustStoreError.storage
        }
        pinsByScope.removeValue(forKey: scope)
    }

    public func wipeAll() async throws {
        if failNextWipe {
            throw ConfidentialTrustStoreError.storage
        }
        pinsByScope.removeAll()
    }
}
