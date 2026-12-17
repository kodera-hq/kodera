import Foundation
import KoderaDomain

/// Sticky per-session security classification of a workspace channel.
///
/// Mirrors the web `room-boundary.ts` contract: once a channel has been observed as confidential
/// or encrypted during a session, removing the marker yields `.quarantined` and NEVER falls back
/// to plaintext. Only `.ordinary` permits plaintext messaging.
public enum ConfidentialBoundaryState: Equatable, Sendable {
    /// Explicitly non-confidential (`isConfidential == false`) and never observed protected.
    case ordinary
    /// Confidentiality not yet known (`isConfidential == nil`) and never observed protected.
    case unknown
    /// Confidential channel with a ready session and locally verified, user-pinned roster devices.
    case confidentialVerified
    /// Confidential channel with a ready encrypted session where verification is incomplete or rekey is pending.
    case confidentialUnverified
    /// Confidential channel without a usable encrypted session yet (locked, resolving, awaiting keys, disabled, etc.).
    case confidentialUnavailable
    /// Fail-closed quarantine: marker removed after protection, mismatched channel binding, or invalid metadata.
    case quarantined(ConfidentialQuarantineReason)

    /// Plaintext messaging is permitted strictly for `.ordinary` channels.
    public var permitsPlaintext: Bool {
        self == .ordinary
    }

    /// True whenever the channel must render the confidential surface and never the plaintext timeline.
    public var isConfidentialOrQuarantined: Bool {
        switch self {
        case .confidentialVerified, .confidentialUnverified, .confidentialUnavailable, .quarantined:
            return true
        case .ordinary, .unknown:
            return false
        }
    }
}

/// Reasons a channel enters fail-closed quarantine.
public enum ConfidentialQuarantineReason: Equatable, Sendable {
    /// The confidential marker was removed or flipped after the channel was observed as protected.
    case markerRemoved
    /// Encryption/confidentiality state metadata was invalid or malformed.
    case invalidMarker
    /// The relay room metadata pointed to a different channel.
    case channelMismatch
    /// The advertised encryption algorithm conflicted with the confidential boundary.
    case algorithmMismatch
}

/// Features explicitly refused on confidential channels (D-G5 & FFI-ADR-0002 §2).
public enum ConfidentialUnsupportedReason: Equatable, Sendable {
    /// Legacy Megolm (`m.megolm.v1.aes-sha2`) or other unsupported room encryption algorithm.
    case legacyEncryption
    /// Voice/video calls on a confidential channel (never start an unencrypted call).
    case confidentialCalls
    /// Shared Pages/Docs on a confidential channel (`KDE1`; never open a plaintext Page).
    case confidentialPages
}

/// Verification level of a ready confidential session.
public enum ConfidentialVerificationLevel: Equatable, Sendable {
    case verified
    case unverified
}

/// Locally checked cross-signing verification state for one roster device.
public enum ConfidentialDeviceVerificationState: Equatable, Sendable {
    case signed
    case missing
    case invalid
}

/// Locally checked cross-signing evidence for one device in the confidential roster.
public struct ConfidentialDeviceVerificationRecord: Equatable, Sendable {
    public let deviceId: String
    public let state: ConfidentialDeviceVerificationState
    public let signingKeyBase64: String?
    public let masterKeyBase64: String?

    public init(
        deviceId: String,
        state: ConfidentialDeviceVerificationState,
        signingKeyBase64: String?,
        masterKeyBase64: String?
    ) {
        self.deviceId = deviceId
        self.state = state
        self.signingKeyBase64 = signingKeyBase64
        self.masterKeyBase64 = masterKeyBase64
    }
}

/// Public session evidence used to classify a confidential channel as verified, unverified, or unavailable.
/// Carries no secret key material.
public struct ConfidentialSessionVerificationEvidence: Equatable, Sendable {
    public let sessionReady: Bool
    public let rekeyRequired: Bool
    public let roster: [ConfidentialRosterEntry]
    public let verifiedDevices: [ConfidentialDeviceVerificationRecord]
    /// User-pinned master keys keyed by device UUID.
    public let trustedMasterKeys: [String: String]
    public let ownDeviceId: String?
    public let ownSigningKeyBase64: String?

    public init(
        sessionReady: Bool,
        rekeyRequired: Bool,
        roster: [ConfidentialRosterEntry],
        verifiedDevices: [ConfidentialDeviceVerificationRecord],
        trustedMasterKeys: [String: String],
        ownDeviceId: String?,
        ownSigningKeyBase64: String?
    ) {
        self.sessionReady = sessionReady
        self.rekeyRequired = rekeyRequired
        self.roster = roster
        self.verifiedDevices = verifiedDevices
        self.trustedMasterKeys = trustedMasterKeys
        self.ownDeviceId = ownDeviceId
        self.ownSigningKeyBase64 = ownSigningKeyBase64
    }
}

/// Sticky per-session boundary tracker preventing downgrade from confidential/encrypted to plaintext.
public struct ConfidentialBoundaryTracker: Equatable, Sendable {
    public static let legacyMegolmAlgorithm = "m.megolm.v1.aes-sha2"

    private struct ChannelKey: Hashable, Sendable {
        let organisationId: String
        let channelId: String
    }

    private var protectedChannels: Set<ChannelKey> = []
    private var quarantinedChannels: [ChannelKey: ConfidentialQuarantineReason] = [:]
    private var unsupportedReasons: [ChannelKey: ConfidentialUnsupportedReason] = [:]

    public init() {}

    /// Marks `(organisationId, channelId)` as protected for the lifetime of this session tracker.
    public mutating func markProtected(organisationId: String, channelId: String) {
        protectedChannels.insert(ChannelKey(organisationId: organisationId, channelId: channelId))
    }

    /// Returns whether `(organisationId, channelId)` has ever been observed as confidential or encrypted.
    public func isProtected(organisationId: String, channelId: String) -> Bool {
        protectedChannels.contains(ChannelKey(organisationId: organisationId, channelId: channelId))
    }

    /// Returns the sticky quarantine reason if this channel was quarantined during the session.
    public func quarantineReason(organisationId: String, channelId: String) -> ConfidentialQuarantineReason? {
        quarantinedChannels[ChannelKey(organisationId: organisationId, channelId: channelId)]
    }

    /// Returns the sticky unsupported-feature reason (e.g. `.legacyEncryption` for Megolm) if observed.
    public func unsupportedReason(organisationId: String, channelId: String) -> ConfidentialUnsupportedReason? {
        unsupportedReasons[ChannelKey(organisationId: organisationId, channelId: channelId)]
    }

    /// Permanently quarantines `(organisationId, channelId)` for this session.
    @discardableResult
    public mutating func quarantine(
        organisationId: String,
        channelId: String,
        reason: ConfidentialQuarantineReason
    ) -> ConfidentialBoundaryState {
        let key = ChannelKey(organisationId: organisationId, channelId: channelId)
        protectedChannels.insert(key)
        quarantinedChannels[key] = reason
        return .quarantined(reason)
    }

    /// Observes current channel metadata and returns its fail-closed `ConfidentialBoundaryState`.
    ///
    /// Once marked confidential (`isConfidential == true`) or encrypted, removing the marker
    /// (`isConfidential == false` or `nil`) transitions the channel to `.quarantined(.markerRemoved)`
    /// and NEVER returns `.ordinary`.
    @discardableResult
    public mutating func observeChannel(
        organisationId: String,
        channelId: String,
        isConfidential: Bool?,
        algorithm: String? = nil,
        encrypted: Bool = false
    ) -> ConfidentialBoundaryState {
        let key = ChannelKey(organisationId: organisationId, channelId: channelId)
        let normalizedAlgorithm = algorithm?.trimmingCharacters(in: .whitespacesAndNewlines)
        let hasAlgorithm = normalizedAlgorithm.map { !$0.isEmpty } ?? false

        if isConfidential == true || encrypted || hasAlgorithm {
            protectedChannels.insert(key)
        }

        if let alg = normalizedAlgorithm, alg == Self.legacyMegolmAlgorithm {
            unsupportedReasons[key] = .legacyEncryption
        }

        if let existingQuarantine = quarantinedChannels[key] {
            return .quarantined(existingQuarantine)
        }

        if unsupportedReasons[key] == .legacyEncryption {
            return .confidentialUnavailable
        }

        switch isConfidential {
        case false?:
            if protectedChannels.contains(key) {
                quarantinedChannels[key] = .markerRemoved
                return .quarantined(.markerRemoved)
            }
            return .ordinary

        case nil:
            if protectedChannels.contains(key) {
                quarantinedChannels[key] = .markerRemoved
                return .quarantined(.markerRemoved)
            }
            return .unknown

        case true?:
            if let alg = normalizedAlgorithm, !alg.isEmpty {
                if alg == ConfidentialRelayAlgorithm.openMLS.rawValue || alg == Self.legacyMegolmAlgorithm {
                    return .confidentialUnavailable
                }
                quarantinedChannels[key] = .algorithmMismatch
                return .quarantined(.algorithmMismatch)
            }
            return .confidentialUnavailable
        }
    }

    /// Resets all tracked channel boundaries (e.g. on sign-out or session end).
    public mutating func clear() {
        protectedChannels.removeAll()
        quarantinedChannels.removeAll()
        unsupportedReasons.removeAll()
    }

    /// Returns `.legacyEncryption` when a channel advertises Megolm or any non-OpenMLS algorithm.
    public static func unsupportedReason(forAlgorithm algorithm: String?) -> ConfidentialUnsupportedReason? {
        guard let raw = algorithm?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return nil
        }
        if raw == ConfidentialRelayAlgorithm.openMLS.rawValue {
            return nil
        }
        return .legacyEncryption
    }

    /// Classifies live confidential session evidence without ever admitting plaintext.
    public static func classifySession(
        _ evidence: ConfidentialSessionVerificationEvidence
    ) -> ConfidentialBoundaryState {
        guard evidence.sessionReady, !evidence.roster.isEmpty else {
            return .confidentialUnavailable
        }
        guard !evidence.rekeyRequired,
              let ownDeviceId = evidence.ownDeviceId,
              let ownSigningKey = evidence.ownSigningKeyBase64 else {
            return .confidentialUnverified
        }

        var verifiedById: [String: ConfidentialDeviceVerificationRecord] = [:]
        verifiedById.reserveCapacity(evidence.verifiedDevices.count)
        for device in evidence.verifiedDevices {
            // Duplicate device records fail closed to unverified.
            if verifiedById.updateValue(device, forKey: device.deviceId) != nil {
                return .confidentialUnverified
            }
        }
        guard verifiedById.count == evidence.roster.count else {
            return .confidentialUnverified
        }

        var sawOwn = false
        for member in evidence.roster {
            guard let record = verifiedById[member.deviceId] else {
                return .confidentialUnverified
            }
            if member.deviceId == ownDeviceId {
                guard member.signingKeyBase64 == ownSigningKey else {
                    return .confidentialUnverified
                }
                sawOwn = true
                continue
            }
            guard record.state == .signed,
                  record.signingKeyBase64 == member.signingKeyBase64,
                  let masterKey = record.masterKeyBase64,
                  !masterKey.isEmpty,
                  evidence.trustedMasterKeys[member.deviceId] == masterKey else {
                return .confidentialUnverified
            }
        }

        return sawOwn ? .confidentialVerified : .confidentialUnverified
    }
}
