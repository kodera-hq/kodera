import Foundation
import Darwin

public enum ConfidentialVaultError: Error, Equatable, Sendable {
    case invalidInput, capacity, hostCipherUnavailable, restoreRequired
    case hostStorageConflict, hostStorageUnavailable, cancelled, committedDuringAbort
    case quarantined, teardownIncomplete
}

public enum ConfidentialVaultBounds: Sendable {
    public static let maxKmve1Bytes = 4_096
    public static let maxDeviceCheckpointBytes = 17 * 1024 * 1024
    public static let maxKdr1Bytes = 17 * 1024 * 1024
    public static let maxKri1Bytes = 73 + 14 * 1024 * 1024
    public static let maxKrh1Bytes = 12 + 17 * 1024 * 1024
    public static let exactKrs1Bytes = 5
    public static let maxRoomMarksBytes = 1_048_576
    public static let maxPendingSendsCount = 256
    public static let maxPendingSendItemBytes = 262_144
    public static let maxPendingSendsTotalBytes = 4 * 1024 * 1024
    public static let maxDeviceHttpRecordBytes = 65_536
    public static let maxSealedHistoryBytes = 1_048_576 + 32
}

public enum ConfidentialVaultNamespace: Sendable {
    public static let keychainService = "io.kodera.e2ee.vault"
    public static let keyAliasPrefix = "io.kodera.e2ee.vault."
    public static let directoryName = "kodera-e2ee-vault"

    public static func validateID(_ id: String) throws {
        guard (1...128).contains(id.utf8.count), id.unicodeScalars.allSatisfy({ scalar in
            let v = scalar.value
            return (48...57).contains(v) || (65...90).contains(v) || (97...122).contains(v)
                || v == 45 || v == 95
        }) else { throw ConfidentialVaultError.invalidInput }
    }
}

/// Independent of the store mutex. The lifecycle owner must invalidate before switching authority
/// or closing handles; no callback, networking, or handle re-entry occurs under this lock.
public final class ConfidentialAuthorityToken: @unchecked Sendable {
    public enum Invalidation: Sendable { case signOut, accountSwitch, organisationSwitch, revocation, teardown }
    private let lock = NSLock()
    private var current = true
    private var cancelled = false
    private var quarantined = false
    public init() {}
    public func invalidate(_ reason: Invalidation) { lock.withLock { current = false } }
    public func cancel() { lock.withLock { cancelled = true } }
    public func checkCurrent() throws {
        try lock.withLock {
            if quarantined { throw ConfidentialVaultError.quarantined }
            guard current && !cancelled else { throw ConfidentialVaultError.cancelled }
        }
    }
    func quarantine() { lock.withLock { quarantined = true } }
}

/// Byte access is explicit and intended only for the dedicated unlock/backup boundary.
/// Swift heap copies and compiler spills cannot be guaranteed to be physically erased.
public struct ConfidentialSecretBytes: Sendable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    final class Storage: @unchecked Sendable {
        let buffer: UnsafeMutableRawBufferPointer
        private let lock = NSLock()
        private let beforeDeallocate: (@Sendable (UnsafeRawBufferPointer) -> Void)?
        init(beforeDeallocate: (@Sendable (UnsafeRawBufferPointer) -> Void)? = nil) {
            buffer = .allocate(byteCount: 32, alignment: MemoryLayout<UInt8>.alignment)
            self.beforeDeallocate = beforeDeallocate
        }
        func withUnsafeBytes<T>(_ body: (UnsafeRawBufferPointer) throws -> T) rethrows -> T {
            try lock.withLock {
                try body(UnsafeRawBufferPointer(buffer))
            }
        }
        func zeroize() {
            lock.withLock {
                if let base = buffer.baseAddress {
                    _ = memset_s(base, buffer.count, 0, buffer.count)
                }
            }
        }
        deinit {
            zeroize()
            beforeDeallocate?(UnsafeRawBufferPointer(buffer))
            buffer.deallocate()
        }
    }
    private let storage: Storage
    public init(_ bytes: Data) throws {
        guard bytes.count == 32 else { throw ConfidentialVaultError.invalidInput }
        try self.init { result in bytes.withUnsafeBytes { result.copyMemory(from: $0) } }
    }
    init(initializing body: (UnsafeMutableRawBufferPointer) throws -> Void) throws {
        let storage = Storage()
        try body(storage.buffer)
        self.storage = storage
    }
    public func withUnsafeBytes<T>(_ body: (UnsafeRawBufferPointer) throws -> T) rethrows -> T {
        try storage.withUnsafeBytes(body)
    }
    /// Deterministically zeroes the underlying 32-byte buffer via `memset_s`.
    /// Safe to call multiple times and idempotent with `deinit`.
    public func zeroize() {
        storage.zeroize()
    }
    public var description: String { "[redacted]" }
    public var debugDescription: String { "[redacted]" }
    public var customMirror: Mirror { Mirror(self, children: [Mirror.Child]()) }
}

public struct ConfidentialRoomScope: Sendable, Equatable, Codable {
    public let ownerID: String
    public let orgID: String
    public let membershipID: String
    public let devicePublicKey: String
    public let deviceID: String
    public let roomID: String
    public init(ownerID: String, orgID: String, membershipID: String, devicePublicKey: String, deviceID: String, roomID: String) {
        self.ownerID = ownerID
        self.orgID = orgID
        self.membershipID = membershipID
        self.devicePublicKey = devicePublicKey
        self.deviceID = deviceID
        self.roomID = roomID
    }
}

public struct ConfidentialPendingSend: Sendable, Equatable, Codable {
    public let id: String
    public let ciphertext: Data
    public init(id: String, ciphertext: Data) {
        self.id = id
        self.ciphertext = ciphertext
    }
}

public struct ConfidentialPendingDigest: Sendable, Equatable, Codable {
    public let id: String
    public let digest: Data
    public init(id: String, digest: Data) {
        self.id = id
        self.digest = digest
    }
}

public struct ConfidentialHistoryReceipt: Sendable, Equatable, Codable {
    public let sequence: UInt64
    public let receiptID: String
    public let digest: Data
    public init(sequence: UInt64, receiptID: String, digest: Data) {
        self.sequence = sequence
        self.receiptID = receiptID
        self.digest = digest
    }
}

public struct ConfidentialWelcomeBinding: Sendable, Equatable, Codable {
    public let epoch: UInt64
    public let sequence: UInt64
    public let envelopeID: String
    public let digest: Data
    public init(epoch: UInt64, sequence: UInt64, envelopeID: String, digest: Data) {
        self.epoch = epoch
        self.sequence = sequence
        self.envelopeID = envelopeID
        self.digest = digest
    }
}

public struct ConfidentialDeviceCasRequest: Sendable, Equatable, Codable {
    public let expectedHostGen: UInt64
    public let newHostGen: UInt64
    public let expectedDeviceNativeGen: UInt64
    public let newNativeGen: UInt64
    public let kmve1: Data
    public let checkpoint: Data
    public let httpRecord: Data
    public init(expectedHostGen: UInt64, newHostGen: UInt64, expectedDeviceNativeGen: UInt64, newNativeGen: UInt64, kmve1: Data, checkpoint: Data, httpRecord: Data) {
        self.expectedHostGen = expectedHostGen
        self.newHostGen = newHostGen
        self.expectedDeviceNativeGen = expectedDeviceNativeGen
        self.newNativeGen = newNativeGen
        self.kmve1 = kmve1
        self.checkpoint = checkpoint
        self.httpRecord = httpRecord
    }
}

public struct ConfidentialHistoryPin: Sendable, Equatable, Codable {
    public let scope: ConfidentialRoomScope
    public let expectedGeneration: UInt64
    public let generation: UInt64
    public let checkpointSHA256: Data
    public let cursor: UInt64
    public let receipts: [ConfidentialHistoryReceipt]
    public let sealedHistory: Data
    public init(scope: ConfidentialRoomScope, expectedGeneration: UInt64, generation: UInt64, checkpointSHA256: Data, cursor: UInt64, receipts: [ConfidentialHistoryReceipt], sealedHistory: Data) {
        self.scope = scope
        self.expectedGeneration = expectedGeneration
        self.generation = generation
        self.checkpointSHA256 = checkpointSHA256
        self.cursor = cursor
        self.receipts = receipts
        self.sealedHistory = sealedHistory
    }
}

public struct ConfidentialRoomCasRequest: Sendable, Equatable, Codable {
    public let scope: ConfidentialRoomScope
    public let expectedRoomGen: UInt64
    public let roomGen: UInt64
    public let expectedMarksGen: UInt64
    public let marksGen: UInt64
    public let epoch: UInt64
    public let cursor: UInt64
    public let checkpoint: Data
    public let marks: Data
    public let pendingSends: [ConfidentialPendingSend]
    public let historyPin: ConfidentialHistoryPin?
    public init(scope: ConfidentialRoomScope, expectedRoomGen: UInt64, roomGen: UInt64, expectedMarksGen: UInt64, marksGen: UInt64, epoch: UInt64, cursor: UInt64, checkpoint: Data, marks: Data, pendingSends: [ConfidentialPendingSend], historyPin: ConfidentialHistoryPin? = nil) {
        self.scope = scope
        self.expectedRoomGen = expectedRoomGen
        self.roomGen = roomGen
        self.expectedMarksGen = expectedMarksGen
        self.marksGen = marksGen
        self.epoch = epoch
        self.cursor = cursor
        self.checkpoint = checkpoint
        self.marks = marks
        self.pendingSends = pendingSends
        self.historyPin = historyPin
    }
}

public struct ConfidentialInitialRoomCasRequest: Sendable, Equatable, Codable {
    public let scope: ConfidentialRoomScope
    public let device: ConfidentialDeviceCasRequest
    public let room: ConfidentialRoomCasRequest
    public let welcome: ConfidentialWelcomeBinding?
    public init(scope: ConfidentialRoomScope, device: ConfidentialDeviceCasRequest, room: ConfidentialRoomCasRequest, welcome: ConfidentialWelcomeBinding? = nil) {
        self.scope = scope
        self.device = device
        self.room = room
        self.welcome = welcome
    }
}

public struct ConfidentialDeviceAck: Sendable, Equatable, Codable {
    public let hostGen: UInt64
    public let nativeGen: UInt64
    public let checkpointSHA256: Data
    public let httpRecordSHA256: Data
    public init(hostGen: UInt64, nativeGen: UInt64, checkpointSHA256: Data, httpRecordSHA256: Data) {
        self.hostGen = hostGen
        self.nativeGen = nativeGen
        self.checkpointSHA256 = checkpointSHA256
        self.httpRecordSHA256 = httpRecordSHA256
    }
}

public struct ConfidentialCasAck: Sendable, Equatable, Codable {
    public let roomGeneration: UInt64
    public let marksGeneration: UInt64
    public let checkpointSHA256: Data
    public let marksSHA256: Data
    public let pendingSends: [ConfidentialPendingDigest]
    public let device: ConfidentialDeviceAck?
    public init(roomGeneration: UInt64, marksGeneration: UInt64, checkpointSHA256: Data, marksSHA256: Data, pendingSends: [ConfidentialPendingDigest], device: ConfidentialDeviceAck? = nil) {
        self.roomGeneration = roomGeneration
        self.marksGeneration = marksGeneration
        self.checkpointSHA256 = checkpointSHA256
        self.marksSHA256 = marksSHA256
        self.pendingSends = pendingSends
        self.device = device
    }
}

public struct ConfidentialRoomRecord: Sendable, Equatable, Codable {
    public let request: ConfidentialRoomCasRequest
    public let welcome: ConfidentialWelcomeBinding?
    public init(request: ConfidentialRoomCasRequest, welcome: ConfidentialWelcomeBinding? = nil) {
        self.request = request
        self.welcome = welcome
    }
}

public struct ConfidentialVaultSnapshot: Sendable, Equatable, Codable {
    public let device: ConfidentialDeviceCasRequest?
    public let rooms: [String: ConfidentialRoomRecord]
    public init(device: ConfidentialDeviceCasRequest? = nil, rooms: [String: ConfidentialRoomRecord]) {
        self.device = device
        self.rooms = rooms
    }
}

public enum ConfidentialCasOutcome: Sendable, Equatable {
    case committed(ConfidentialCasAck)
}
