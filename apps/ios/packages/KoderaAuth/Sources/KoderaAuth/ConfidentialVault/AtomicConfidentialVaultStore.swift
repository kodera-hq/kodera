import Foundation
import CryptoKit
import Darwin

public final class ConfidentialVaultExecutor: Sendable {
    private let queue = DispatchQueue(label: "io.kodera.e2ee.vault.executor", qos: .userInitiated)
    public init() {}
    // async dispatch is deliberate: DispatchQueue.sync may execute on the calling main thread.
    private final class Job<T>: @unchecked Sendable {
        var work: (() throws -> T)?
        let gate = NSLock()
        var result: Result<T, Error>?
        init(_ work: @escaping () throws -> T) { self.work = work }
    }
    public func execute<T>(_ work: () throws -> T) throws -> T {
        dispatchPrecondition(condition: .notOnQueue(queue))
        return try withoutActuallyEscaping(work) { escaped in
            let job = Job(escaped)
            let finished = DispatchSemaphore(value: 0)
            queue.async {
                dispatchPrecondition(condition: .notOnQueue(.main))
                let result = Result { try job.work!() }
                // Release the borrowed closure before waking the caller. Merely signalling while
                // the worker still retains it would violate withoutActuallyEscaping's lifetime.
                job.gate.withLock { job.work = nil; job.result = result }
                finished.signal()
            }
            finished.wait()
            return try job.gate.withLock { try job.result!.get() }
        }
    }
    public func run<T: Sendable>(_ work: @escaping @Sendable () throws -> T) async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            queue.async {
                dispatchPrecondition(condition: .notOnQueue(.main))
                continuation.resume(with: Result { try work() })
            }
        }
    }
}

struct ConfidentialVaultHooks: Sendable {
    var beforeCommit: @Sendable () throws -> Void = {}
    var afterCommit: @Sendable () -> Void = {}
    var beforeSync: @Sendable (Int32) throws -> Void = { _ in }
}

/// Encrypted records are opaque: identity derivation, admission and backup inspection remain in
/// the authoritative engine. No all-storage rollback detection is claimed without an OS anchor.
public final class AtomicConfidentialVaultStore: @unchecked Sendable {
    public let vaultId: String
    public let directory: URL
    private let root: URL
    private let authority: ConfidentialAuthorityToken
    private let executor = ConfidentialVaultExecutor()
    private let asyncExecutor = ConfidentialVaultExecutor()
    private let mutex = NSLock()
    private let hooks: ConfidentialVaultHooks
    private let lockURL: URL
    private let tombstone: URL
    private let manifestLimit = 4 * 1024 * 1024
    private struct Blob: Codable, Equatable { let digest: String; let size: Int }
    private struct Device: Codable {
        let host: UInt64; let native: UInt64
        let kmve1: Blob; let checkpoint: Blob; let http: Blob
    }
    private struct Pending: Codable { let id: String; let blob: Blob }
    private struct Room: Codable {
        let scope: ConfidentialRoomScope
        let generation: UInt64; let marksGeneration: UInt64; let epoch: UInt64; let cursor: UInt64
        let checkpoint: Blob; let marks: Blob; let pending: [Pending]
        let welcome: ConfidentialWelcomeBinding?
        let initial: Bool
        let deviceAcknowledgement: ConfidentialDeviceAck?
    }
    private struct Pin: Codable {
        let metadata: ConfidentialHistoryPin
        let history: Blob
        let committedRoom: Room?
    }
    private struct Manifest: Codable {
        let version: Int
        let vaultId: String
        var device: Device?
        var rooms: [String: Room] = [:]
        var pins: [String: Pin] = [:]
    }
    @available(*, noasync, message: "Use openAsync from asynchronous contexts")
    public convenience init(vaultId: String, baseDirectory: URL? = nil,
                            authority: ConfidentialAuthorityToken) throws {
        try self.init(vaultId: vaultId, baseDirectory: baseDirectory, authority: authority, hooks: .init())
    }
    init(vaultId: String, baseDirectory: URL? = nil, authority: ConfidentialAuthorityToken,
         hooks: ConfidentialVaultHooks) throws {
        try ConfidentialVaultNamespace.validateID(vaultId)
        try authority.checkCurrent()
        let base: URL
        do {
            base = try baseDirectory ?? FileManager.default.url(for: .applicationSupportDirectory,
                in: .userDomainMask, appropriateFor: nil, create: false)
        } catch { throw ConfidentialVaultError.hostStorageUnavailable }
        guard base.isFileURL else { throw ConfidentialVaultError.invalidInput }
        self.vaultId = vaultId
        self.authority = authority
        self.hooks = hooks
        root = base.appendingPathComponent(ConfidentialVaultNamespace.directoryName, isDirectory: true)
        directory = root.appendingPathComponent(vaultId, isDirectory: true)
        // Stable lock inode outside the wiped directory prevents reopening a second lock during teardown.
        lockURL = root.appendingPathComponent(".locks").appendingPathComponent(vaultId).appendingPathComponent(".vault.lock")
        tombstone = root.appendingPathComponent("." + vaultId + ".teardown")
        do {
            try executor.execute {
                var info = stat()
                if lstat(base.path, &info) == 0 {
                    guard (info.st_mode & S_IFMT) == S_IFDIR else { throw ConfidentialVaultError.hostStorageUnavailable }
                } else {
                    guard errno == ENOENT else { throw ConfidentialVaultError.hostStorageUnavailable }
                    try FileManager.default.createDirectory(at: base, withIntermediateDirectories: true,
                        attributes: [.posixPermissions: 0o700])
                }
                try Self.makeDirectory(root)
                try Self.makeDirectory(lockURL.deletingLastPathComponent().deletingLastPathComponent())
                try Self.makeDirectory(lockURL.deletingLastPathComponent())
                try Self.makeDirectory(directory)
            }
        } catch { throw ConfidentialVaultError.hostStorageUnavailable }
        try locked {
            // Preserve a durable empty authority before the first immutable blob is written.
            var info = stat()
            let target = directory.appendingPathComponent("manifest.json")
            if lstat(target.path, &info) != 0 {
                guard errno == ENOENT else { throw ConfidentialVaultError.hostStorageUnavailable }
                guard try !hasBlobs() else { throw ConfidentialVaultError.restoreRequired }
                let bytes = try JSONEncoder().encode(Manifest(version: 1, vaultId: vaultId))
                let temp = try writeTemporary(bytes, target: target)
                defer { _ = unlink(temp.path) }
                guard rename(temp.path, target.path) == 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
                try syncDirectory(required: true)
            }
        }
    }
    private static func makeDirectory(_ url: URL) throws {
        var info = stat()
        if lstat(url.path, &info) == 0 {
            guard (info.st_mode & S_IFMT) == S_IFDIR else { throw ConfidentialVaultError.hostStorageUnavailable }
        } else {
            guard errno == ENOENT else { throw ConfidentialVaultError.hostStorageUnavailable }
            try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true,
                attributes: [.posixPermissions: 0o700])
        }
        guard chmod(url.path, 0o700) == 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
        try exclude(url)
    }
    private static func exclude(_ url: URL) throws {
        var mutable = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try mutable.setResourceValues(values)
    }
    private func locked<T>(allowTeardown: Bool = false, _ body: () throws -> T) throws -> T {
        if !allowTeardown { try authority.checkCurrent() }
        return try executor.execute {
            try mutex.withLock {
                let fd = open(lockURL.path, O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0o600)
                guard fd >= 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
                defer { _ = close(fd) }
                while flock(fd, LOCK_EX) != 0 {
                    guard errno == EINTR else { throw ConfidentialVaultError.hostStorageUnavailable }
                }
                defer { _ = flock(fd, LOCK_UN) }
                do {
                    try Self.exclude(lockURL)
                    if !allowTeardown {
                        try authority.checkCurrent()
                        var markerInfo = stat()
                        if lstat(tombstone.path, &markerInfo) == 0 || errno != ENOENT {
                            throw ConfidentialVaultError.teardownIncomplete
                        }
                    }
                    return try body()
                } catch let error as ConfidentialVaultError { throw error }
                catch { throw ConfidentialVaultError.hostStorageUnavailable }
            }
        }
    }
    static func digest(_ data: Data) -> Data { Data(SHA256.hash(data: data)) }
    private static func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }
    private func blobURL(_ blob: Blob) throws -> URL {
        guard blob.digest.utf8.count == 64, blob.digest.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }),
              blob.size >= 0 else { throw ConfidentialVaultError.invalidInput }
        return directory.appendingPathComponent(blob.digest + ".blob")
    }
    private func boundedRead(_ url: URL, max: Int, exact: Int? = nil) throws -> Data {
        let fd = open(url.path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK)
        guard fd >= 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
        defer { _ = close(fd) }
        var info = stat()
        guard fstat(fd, &info) == 0, (info.st_mode & S_IFMT) == S_IFREG else {
            throw ConfidentialVaultError.hostStorageUnavailable
        }
        guard info.st_size >= 0, info.st_size <= max else { throw ConfidentialVaultError.capacity }
        if let exact, info.st_size != exact { throw ConfidentialVaultError.invalidInput }
        var bytes = Data(count: Int(info.st_size))
        try bytes.withUnsafeMutableBytes { raw in
            var offset = 0
            while offset < raw.count {
                let count = read(fd, raw.baseAddress!.advanced(by: offset), raw.count - offset)
                if count < 0 && errno == EINTR { continue }
                guard count > 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
                offset += count
            }
        }
        var extra: UInt8 = 0
        var trailing: Int
        repeat { trailing = read(fd, &extra, 1) } while trailing < 0 && errno == EINTR
        guard trailing >= 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
        guard trailing == 0 else { throw ConfidentialVaultError.capacity }
        return bytes
    }
    private func readBlob(_ blob: Blob, max: Int, exact: Int? = nil) throws -> Data {
        guard blob.size <= max else { throw ConfidentialVaultError.capacity }
        let data = try boundedRead(blobURL(blob), max: max, exact: exact)
        guard data.count == blob.size, Self.hex(Self.digest(data)) == blob.digest else {
            throw ConfidentialVaultError.hostStorageUnavailable
        }
        return data
    }
    private func hasBlobs() throws -> Bool {
        try FileManager.default.contentsOfDirectory(atPath: directory.path).contains { $0.hasSuffix(".blob") }
    }
    private func validateBlob(_ blob: Blob, max: Int, minimum: Int = 0) throws {
        _ = try blobURL(blob)
        guard blob.size >= minimum else { throw ConfidentialVaultError.invalidInput }
        guard blob.size <= max else { throw ConfidentialVaultError.capacity }
    }
    private func validateRoomMetadata(_ room: Room) throws {
        try validateScope(room.scope)
        guard room.generation > 0, room.marksGeneration > 0, !room.initial || room.generation == 1 else {
            throw ConfidentialVaultError.invalidInput
        }
        try validateBlob(room.checkpoint,
            max: room.initial ? 12 + ConfidentialVaultBounds.maxKri1Bytes : ConfidentialVaultBounds.maxKrh1Bytes, minimum: 1)
        try validateBlob(room.marks, max: ConfidentialVaultBounds.maxRoomMarksBytes, minimum: 1)
        guard room.pending.count <= ConfidentialVaultBounds.maxPendingSendsCount else { throw ConfidentialVaultError.capacity }
        var total = 0, ids = Set<String>()
        for item in room.pending {
            try ConfidentialVaultNamespace.validateID(item.id)
            guard ids.insert(item.id).inserted else { throw ConfidentialVaultError.invalidInput }
            try validateBlob(item.blob, max: ConfidentialVaultBounds.maxPendingSendItemBytes, minimum: 1)
            total += item.blob.size
        }
        guard total <= ConfidentialVaultBounds.maxPendingSendsTotalBytes else { throw ConfidentialVaultError.capacity }
        if let device = room.deviceAcknowledgement {
            guard room.initial, device.hostGen > 0, device.hostGen >= device.nativeGen,
                  device.checkpointSHA256.count == 32, device.httpRecordSHA256.count == 32 else {
                throw ConfidentialVaultError.invalidInput
            }
        }
        if let welcome = room.welcome {
            try ConfidentialVaultNamespace.validateID(welcome.envelopeID)
            guard welcome.digest.count == 32, welcome.sequence <= room.cursor else { throw ConfidentialVaultError.invalidInput }
        }
    }
    private func readManifest() throws -> Manifest {
        let url = directory.appendingPathComponent("manifest.json")
        var info = stat()
        if lstat(url.path, &info) != 0 {
            guard errno == ENOENT else { throw ConfidentialVaultError.hostStorageUnavailable }
            throw try hasBlobs() ? ConfidentialVaultError.restoreRequired : .hostStorageUnavailable
        }
        let bytes = try boundedRead(url, max: manifestLimit)
        let manifest: Manifest
        do { manifest = try JSONDecoder().decode(Manifest.self, from: bytes) }
        catch { throw try hasBlobs() ? ConfidentialVaultError.restoreRequired : .hostStorageUnavailable }
        guard manifest.version == 1, manifest.vaultId == vaultId,
              manifest.rooms.count <= 256, manifest.pins.count <= 256 else { throw ConfidentialVaultError.invalidInput }
        // Transactional reads validate bounded metadata only; recovery verifies every payload.
        if let d = manifest.device {
            guard d.host > 0, d.host >= d.native else { throw ConfidentialVaultError.invalidInput }
            try validateBlob(d.kmve1, max: ConfidentialVaultBounds.maxKmve1Bytes, minimum: 5)
            try validateBlob(d.checkpoint, max: ConfidentialVaultBounds.maxDeviceCheckpointBytes, minimum: 1)
            try validateBlob(d.http, max: ConfidentialVaultBounds.maxDeviceHttpRecordBytes, minimum: 1)
        }
        for (id, room) in manifest.rooms {
            guard id == room.scope.roomID else { throw ConfidentialVaultError.invalidInput }
            try validateRoomMetadata(room)
        }
        for (id, pin) in manifest.pins {
            try validatePin(pin.metadata, metadataOnly: true)
            try validateBlob(pin.history, max: ConfidentialVaultBounds.maxSealedHistoryBytes, minimum: 32)
            guard id == (try pinID(pin.metadata, historyDigest: Self.dataHex(pin.history.digest))) else {
                throw ConfidentialVaultError.invalidInput
            }
            if let room = pin.committedRoom {
                try validateRoomMetadata(room)
                guard room.scope == pin.metadata.scope, room.generation == pin.metadata.generation,
                      room.cursor == pin.metadata.cursor,
                      try Self.dataHex(room.checkpoint.digest) == pin.metadata.checkpointSHA256 else {
                    throw ConfidentialVaultError.invalidInput
                }
            }
        }
        return manifest
    }
    private func syncFile(_ fd: Int32) throws {
        try hooks.beforeSync(fd)
        if fcntl(fd, F_FULLFSYNC) != 0 && fsync(fd) != 0 { throw ConfidentialVaultError.hostStorageUnavailable }
    }
    private func syncDirectory(required: Bool = false) throws {
        let fd = open(directory.path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
        guard fd >= 0 else {
            if required { throw ConfidentialVaultError.hostStorageUnavailable }
            return
        }
        defer { _ = close(fd) }
        do { try syncFile(fd) } catch { if required { throw error } }
    }
    private func writeTemporary(_ data: Data, target: URL) throws -> URL {
        let temp = URL(fileURLWithPath: target.path + ".tmp." + UUID().uuidString)
        let fd = open(temp.path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0o600)
        guard fd >= 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
        var completed = false
        defer { _ = close(fd); if !completed { _ = unlink(temp.path) } }
        try data.withUnsafeBytes { raw in
            var offset = 0
            while offset < raw.count {
                let count = write(fd, raw.baseAddress!.advanced(by: offset), raw.count - offset)
                if count < 0 && errno == EINTR { continue }
                guard count > 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
                offset += count
            }
        }
        try Self.exclude(temp)
        try syncFile(fd)
        completed = true
        return temp
    }
    private func put(_ data: Data, created: inout [URL]) throws -> Blob {
        let blob = Blob(digest: Self.hex(Self.digest(data)), size: data.count)
        let target = try blobURL(blob)
        if FileManager.default.fileExists(atPath: target.path) {
            _ = try readBlob(blob, max: data.count)
            return blob
        }
        let temp = try writeTemporary(data, target: target)
        defer { _ = unlink(temp.path) }
        guard rename(temp.path, target.path) == 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
        created.append(target)
        try Self.exclude(target)
        return blob
    }
    private func commit(_ manifest: Manifest, created: inout [URL]) throws {
        guard manifest.rooms.count <= 256, manifest.pins.count <= 256 else { throw ConfidentialVaultError.capacity }
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let bytes = try encoder.encode(manifest)
        try cap(bytes, manifestLimit)
        let target = directory.appendingPathComponent("manifest.json")
        try syncDirectory(required: true)
        let temp = try writeTemporary(bytes, target: target)
        defer { _ = unlink(temp.path) }
        try hooks.beforeCommit()
        try authority.checkCurrent()
        guard rename(temp.path, target.path) == 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
        // Immutable blobs are now live: no error path may remove them.
        created.removeAll()
        try syncDirectory(required: true)
        hooks.afterCommit()
        do { try authority.checkCurrent() }
        catch { authority.quarantine(); throw ConfidentialVaultError.committedDuringAbort }
        try? collectOrphans(manifest)
    }
    private func transaction<T>(_ work: (inout Manifest, inout [URL]) throws -> T) throws -> T {
        try locked {
            var manifest = try readManifest()
            var created: [URL] = []
            defer { for url in created { _ = unlink(url.path) } }
            let result = try work(&manifest, &created)
            try commit(manifest, created: &created)
            return result
        }
    }
    private func cap(_ data: Data, _ max: Int) throws {
        guard data.count <= max else { throw ConfidentialVaultError.capacity }
    }
    private func next(_ value: UInt64) throws -> UInt64 {
        guard value < UInt64.max else { throw ConfidentialVaultError.capacity }
        return value + 1
    }
    private func validateScope(_ scope: ConfidentialRoomScope) throws {
        for id in [scope.ownerID, scope.orgID, scope.membershipID, scope.deviceID, scope.roomID] {
            try ConfidentialVaultNamespace.validateID(id)
        }
        guard scope.devicePublicKey.utf8.count == 64, scope.devicePublicKey.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }) else { throw ConfidentialVaultError.invalidInput }
    }
    private func validateDevice(_ req: ConfidentialDeviceCasRequest) throws {
        try cap(req.kmve1, ConfidentialVaultBounds.maxKmve1Bytes)
        try cap(req.checkpoint, ConfidentialVaultBounds.maxDeviceCheckpointBytes)
        try cap(req.httpRecord, ConfidentialVaultBounds.maxDeviceHttpRecordBytes)
        guard req.kmve1.starts(with: Data("KMVE1".utf8)), !req.checkpoint.isEmpty, !req.httpRecord.isEmpty,
              req.newHostGen == (try next(req.expectedHostGen)), req.newHostGen >= req.newNativeGen,
              (try (req.newNativeGen == req.expectedDeviceNativeGen || req.newNativeGen == next(req.expectedDeviceNativeGen))) else {
            throw ConfidentialVaultError.invalidInput
        }
    }
    private func validateRestoredDevice(_ req: ConfidentialDeviceCasRequest) throws {
        try cap(req.kmve1, ConfidentialVaultBounds.maxKmve1Bytes)
        try cap(req.checkpoint, ConfidentialVaultBounds.maxDeviceCheckpointBytes)
        try cap(req.httpRecord, ConfidentialVaultBounds.maxDeviceHttpRecordBytes)
        guard req.kmve1.starts(with: Data("KMVE1".utf8)),
              req.checkpoint.starts(with: Data("KDV1".utf8)),
              req.checkpoint.count > 4,
              !req.httpRecord.isEmpty,
              req.expectedHostGen == 0, req.expectedDeviceNativeGen == 0,
              req.newHostGen >= 1, req.newNativeGen >= 1, req.newHostGen >= req.newNativeGen else {
            throw ConfidentialVaultError.invalidInput
        }
    }
    private func validateCheckpoint(_ record: Data, initial: Bool) throws {
        try cap(record, ConfidentialVaultBounds.maxKrh1Bytes)
        if record.starts(with: Data("KRS1".utf8)) {
            guard record.count == ConfidentialVaultBounds.exactKrs1Bytes else { throw ConfidentialVaultError.capacity }
            guard !initial, record.last == 1 || record.last == 2 else { throw ConfidentialVaultError.invalidInput }
            return
        }
        let wrapped = record.starts(with: Data("KRH1".utf8))
        let offset = wrapped ? 12 : 0
        let limit = initial ? ConfidentialVaultBounds.maxKri1Bytes : ConfidentialVaultBounds.maxKdr1Bytes
        guard record.count <= limit + offset else { throw ConfidentialVaultError.capacity }
        guard record.count > offset + 33 else { throw ConfidentialVaultError.invalidInput }
        let start = record.index(record.startIndex, offsetBy: offset)
        let end = record.index(start, offsetBy: 4)
        guard record[start..<end].elementsEqual((initial ? "KRI1" : "KDR1").utf8) else {
            throw ConfidentialVaultError.invalidInput
        }
    }
    private func validateRoom(_ req: ConfidentialRoomCasRequest, initial: Bool) throws {
        try validateScope(req.scope)
        try validateCheckpoint(req.checkpoint, initial: initial)
        try cap(req.marks, ConfidentialVaultBounds.maxRoomMarksBytes)
        guard !req.checkpoint.isEmpty, !req.marks.isEmpty,
              req.roomGen == (try next(req.expectedRoomGen)), req.marksGen == (try next(req.expectedMarksGen)),
              !initial || req.roomGen == 1 else { throw ConfidentialVaultError.invalidInput }
        guard req.pendingSends.count <= ConfidentialVaultBounds.maxPendingSendsCount else { throw ConfidentialVaultError.capacity }
        var total = 0
        var ids = Set<String>()
        for item in req.pendingSends {
            try ConfidentialVaultNamespace.validateID(item.id)
            guard ids.insert(item.id).inserted, !item.ciphertext.isEmpty else { throw ConfidentialVaultError.invalidInput }
            try cap(item.ciphertext, ConfidentialVaultBounds.maxPendingSendItemBytes)
            // Individual and count caps have already made addition overflow impossible.
            total += item.ciphertext.count
            guard total <= ConfidentialVaultBounds.maxPendingSendsTotalBytes else { throw ConfidentialVaultError.capacity }
        }
        if let pin = req.historyPin {
            try validatePin(pin)
            guard pin.scope == req.scope, pin.expectedGeneration == req.expectedRoomGen,
                  pin.generation == req.roomGen, pin.cursor == req.cursor,
                  pin.checkpointSHA256 == Self.digest(req.checkpoint) else { throw ConfidentialVaultError.invalidInput }
        }
    }
    private func deviceAck(_ device: Device) throws -> ConfidentialDeviceAck {
        try ConfidentialDeviceAck(hostGen: device.host, nativeGen: device.native,
            checkpointSHA256: Self.dataHex(device.checkpoint.digest), httpRecordSHA256: Self.dataHex(device.http.digest))
    }
    private static func dataHex(_ hex: String) throws -> Data {
        let bytes = Array(hex.utf8)
        guard bytes.count == 64 else { throw ConfidentialVaultError.invalidInput }
        func nibble(_ value: UInt8) throws -> UInt8 {
            switch value {
            case 48...57: return value - 48
            case 97...102: return value - 87
            default: throw ConfidentialVaultError.invalidInput
            }
        }
        var result = Data(capacity: 32)
        for index in stride(from: 0, to: bytes.count, by: 2) {
            result.append(try nibble(bytes[index]) * 16 + nibble(bytes[index + 1]))
        }
        return result
    }
    private func ack(_ room: Room, device: Device? = nil) throws -> ConfidentialCasAck {
        try ConfidentialCasAck(roomGeneration: room.generation, marksGeneration: room.marksGeneration,
            checkpointSHA256: Self.dataHex(room.checkpoint.digest), marksSHA256: Self.dataHex(room.marks.digest),
            pendingSends: room.pending.map { try .init(id: $0.id, digest: Self.dataHex($0.blob.digest)) },
            device: device.map(deviceAck) ?? room.deviceAcknowledgement)
    }
    private func checkDeviceExpected(_ req: ConfidentialDeviceCasRequest, manifest: Manifest) throws {
        guard (manifest.device?.host ?? 0) == req.expectedHostGen,
              (manifest.device?.native ?? 0) == req.expectedDeviceNativeGen else { throw ConfidentialVaultError.hostStorageConflict }
    }
    private func saveDevice(_ req: ConfidentialDeviceCasRequest, manifest: inout Manifest, created: inout [URL]) throws -> Device {
        try checkDeviceExpected(req, manifest: manifest)
        let device = try Device(host: req.newHostGen, native: req.newNativeGen,
            kmve1: put(req.kmve1, created: &created), checkpoint: put(req.checkpoint, created: &created),
            http: put(req.httpRecord, created: &created))
        manifest.device = device
        return device
    }
    private func checkRoomExpected(_ req: ConfidentialRoomCasRequest, initial: Bool, manifest: Manifest) throws {
        let current = manifest.rooms[req.scope.roomID]
        guard (current?.generation ?? 0) == req.expectedRoomGen,
              (current?.marksGeneration ?? 0) == req.expectedMarksGen,
              current == nil || current?.scope == req.scope,
              initial ? current == nil : current != nil else { throw ConfidentialVaultError.hostStorageConflict }
        if let current { guard req.epoch >= current.epoch, req.cursor >= current.cursor else { throw ConfidentialVaultError.hostStorageConflict } }
        if let pin = req.historyPin {
            guard let durable = manifest.pins[try pinID(pin)], try loadPin(durable) == pin else { throw ConfidentialVaultError.hostStorageConflict }
        }
    }
    private func saveRoom(_ req: ConfidentialRoomCasRequest, initial: Bool, welcome: ConfidentialWelcomeBinding?,
                          manifest: inout Manifest, created: inout [URL], deviceAcknowledgement: ConfidentialDeviceAck? = nil) throws -> Room {
        try checkRoomExpected(req, initial: initial, manifest: manifest)
        let current = manifest.rooms[req.scope.roomID]
        let room = try Room(scope: req.scope, generation: req.roomGen, marksGeneration: req.marksGen,
            epoch: req.epoch, cursor: req.cursor, checkpoint: put(req.checkpoint, created: &created),
            marks: put(req.marks, created: &created), pending: req.pendingSends.map {
                try Pending(id: $0.id, blob: put($0.ciphertext, created: &created))
            }, welcome: welcome ?? current?.welcome, initial: initial, deviceAcknowledgement: deviceAcknowledgement)
        manifest.rooms[req.scope.roomID] = room
        if let pin = req.historyPin, let durable = manifest.pins[try pinID(pin)] {
            // Commit the exact acknowledgement evidence with the checkpoint. Replay remains possible
            // even if a later room transaction advances before visible delivery is acknowledged.
            manifest.pins[try pinID(pin)] = Pin(metadata: durable.metadata, history: durable.history, committedRoom: room)
        }
        return room
    }
    @available(*, noasync, message: "Use compareAndSwapDeviceAsync from asynchronous contexts")
    public func compareAndSwapDevice(_ req: ConfidentialDeviceCasRequest) throws -> ConfidentialDeviceAck {
        try validateDevice(req)
        try authority.checkCurrent()
        return try transaction { manifest, created in try deviceAck(saveDevice(req, manifest: &manifest, created: &created)) }
    }
    /// Atomically restores an empty vault directly to `req.newHostGen` (`>= 1`) and `req.newNativeGen`
    /// (`<= req.newHostGen`), preserving the backup's host/native generation bindings verbatim.
    /// Refuses with `.hostStorageConflict` if any device or room record already exists.
    @available(*, noasync, message: "Use restoreDeviceAsync from asynchronous contexts")
    public func restoreDevice(_ req: ConfidentialDeviceCasRequest) throws -> ConfidentialDeviceAck {
        try validateRestoredDevice(req)
        try authority.checkCurrent()
        return try transaction { manifest, created in
            guard manifest.device == nil, manifest.rooms.isEmpty else {
                throw ConfidentialVaultError.hostStorageConflict
            }
            return try deviceAck(saveDevice(req, manifest: &manifest, created: &created))
        }
    }
    @available(*, noasync, message: "Use compareAndSwapInitialRoomAsync from asynchronous contexts")
    public func compareAndSwapInitialRoom(_ req: ConfidentialInitialRoomCasRequest) throws -> ConfidentialCasOutcome {
        try validateDevice(req.device)
        try validateRoom(req.room, initial: true)
        guard req.scope == req.room.scope else { throw ConfidentialVaultError.invalidInput }
        if let welcome = req.welcome {
            try ConfidentialVaultNamespace.validateID(welcome.envelopeID)
            guard welcome.digest.count == 32, welcome.epoch == req.room.epoch,
                  welcome.sequence <= req.room.cursor else { throw ConfidentialVaultError.invalidInput }
        }
        try authority.checkCurrent()
        return try transaction { manifest, created in
            try checkDeviceExpected(req.device, manifest: manifest)
            try checkRoomExpected(req.room, initial: true, manifest: manifest)
            let device = try saveDevice(req.device, manifest: &manifest, created: &created)
            return .committed(try ack(saveRoom(req.room, initial: true, welcome: req.welcome,
                manifest: &manifest, created: &created, deviceAcknowledgement: deviceAck(device)), device: device))
        }
    }
    @available(*, noasync, message: "Use compareAndSwapRoomAsync from asynchronous contexts")
    public func compareAndSwapRoom(_ req: ConfidentialRoomCasRequest) throws -> ConfidentialCasOutcome {
        try validateRoom(req, initial: false)
        try authority.checkCurrent()
        return try transaction { manifest, created in
            let room = try saveRoom(req, initial: false, welcome: nil, manifest: &manifest, created: &created)
            let committing = try req.historyPin.map { try pinID($0) }
            manifest.pins = manifest.pins.filter { id, pin in
                id == committing || pin.committedRoom != nil || pin.metadata.scope.roomID != req.scope.roomID
                    || pin.metadata.expectedGeneration >= req.roomGen
            }
            return .committed(try ack(room))
        }
    }
    private func validatePin(_ pin: ConfidentialHistoryPin, metadataOnly: Bool = false) throws {
        try validateScope(pin.scope)
        try cap(pin.sealedHistory, ConfidentialVaultBounds.maxSealedHistoryBytes)
        guard pin.receipts.count <= 256 else { throw ConfidentialVaultError.capacity }
        guard pin.checkpointSHA256.count == 32,
              (try (pin.generation == pin.expectedGeneration || pin.generation == next(pin.expectedGeneration))),
              metadataOnly ? pin.sealedHistory.isEmpty
                : (pin.sealedHistory.count >= 32 && pin.sealedHistory.starts(with: Data("KRY1".utf8))) else {
            throw ConfidentialVaultError.invalidInput
        }
        var ids = Set<String>()
        var previous: UInt64?
        for receipt in pin.receipts {
            try ConfidentialVaultNamespace.validateID(receipt.receiptID)
            guard receipt.digest.count == 32, ids.insert(receipt.receiptID).inserted,
                  receipt.sequence <= pin.cursor, (previous.map({ receipt.sequence > $0 }) ?? true) else { throw ConfidentialVaultError.invalidInput }
            previous = receipt.sequence
        }
    }
    private func pinID(_ pin: ConfidentialHistoryPin) throws -> String {
        try pinID(pin, historyDigest: Self.digest(pin.sealedHistory))
    }
    private func pinID(_ pin: ConfidentialHistoryPin, historyDigest: Data) throws -> String {
        let metadata = ConfidentialHistoryPin(scope: pin.scope, expectedGeneration: pin.expectedGeneration,
            generation: pin.generation, checkpointSHA256: pin.checkpointSHA256, cursor: pin.cursor,
            receipts: pin.receipts, sealedHistory: Data())
        let encoder = JSONEncoder(); encoder.outputFormatting = [.sortedKeys]
        return Self.hex(Self.digest(try encoder.encode(metadata) + historyDigest))
    }
    private func loadPin(_ pin: Pin) throws -> ConfidentialHistoryPin {
        let m = pin.metadata
        guard m.sealedHistory.isEmpty else { throw ConfidentialVaultError.invalidInput }
        return try ConfidentialHistoryPin(scope: m.scope, expectedGeneration: m.expectedGeneration,
            generation: m.generation, checkpointSHA256: m.checkpointSHA256, cursor: m.cursor,
            receipts: m.receipts, sealedHistory: readBlob(pin.history, max: ConfidentialVaultBounds.maxSealedHistoryBytes))
    }
    @available(*, noasync, message: "Use pinHistoryAsync from asynchronous contexts")
    public func pinHistory(_ pin: ConfidentialHistoryPin) throws {
        try validatePin(pin)
        try authority.checkCurrent()
        try transaction { manifest, created in
            guard let room = manifest.rooms[pin.scope.roomID], room.scope == pin.scope,
                  room.generation == pin.expectedGeneration else { throw ConfidentialVaultError.hostStorageConflict }
            if pin.generation == pin.expectedGeneration {
                guard pin.checkpointSHA256 == (try Self.dataHex(room.checkpoint.digest)), pin.cursor == room.cursor else {
                    throw ConfidentialVaultError.hostStorageConflict
                }
            }
            let metadata = ConfidentialHistoryPin(scope: pin.scope, expectedGeneration: pin.expectedGeneration,
                generation: pin.generation, checkpointSHA256: pin.checkpointSHA256, cursor: pin.cursor,
                receipts: pin.receipts, sealedHistory: Data())
            manifest.pins[try pinID(pin)] = try Pin(metadata: metadata, history: put(pin.sealedHistory, created: &created),
                committedRoom: pin.generation == pin.expectedGeneration ? room : nil)
        }
    }
    @available(*, noasync, message: "Use verifyHistoryPinAsync from asynchronous contexts")
    public func verifyHistoryPin(_ pin: ConfidentialHistoryPin, ack: ConfidentialCasAck) throws -> Bool {
        try validatePin(pin)
        return try locked {
            let manifest = try readManifest()
            guard let durable = manifest.pins[try pinID(pin)], try loadPin(durable) == pin,
                  let room = durable.committedRoom, room.scope == pin.scope,
                  room.generation == pin.generation, room.cursor == pin.cursor,
                  ack.roomGeneration == pin.generation, ack.checkpointSHA256 == pin.checkpointSHA256,
                  try self.ack(room) == ack else { return false }
            _ = try roomRecord(room)
            try authority.checkCurrent()
            return true
        }
    }
    /// Call only after encrypted history AND visible page state durably hold all pinned receipts.
    @available(*, noasync, message: "Use retireHistoryPinAsync from asynchronous contexts")
    public func retireHistoryPin(_ pin: ConfidentialHistoryPin, ack: ConfidentialCasAck,
                                 visiblePageDurable: Bool) throws {
        try validatePin(pin)
        guard visiblePageDurable else { throw ConfidentialVaultError.hostStorageConflict }
        try transaction { manifest, _ in
            guard let durable = manifest.pins[try pinID(pin)], try loadPin(durable) == pin,
                  let room = durable.committedRoom, try self.ack(room) == ack,
                  room.generation == pin.generation, ack.checkpointSHA256 == pin.checkpointSHA256 else {
                throw ConfidentialVaultError.hostStorageConflict
            }
            _ = try roomRecord(room)
            manifest.pins.removeValue(forKey: try pinID(pin))
        }
    }
    @available(*, noasync, message: "Use discardUncommittedHistoryPinAsync from asynchronous contexts")
    public func discardUncommittedHistoryPin(_ pin: ConfidentialHistoryPin) throws {
        try validatePin(pin)
        try transaction { manifest, _ in
            let id = try pinID(pin)
            guard let durable = manifest.pins[id] else { return }
            guard durable.committedRoom == nil, try loadPin(durable) == pin else {
                throw ConfidentialVaultError.hostStorageConflict
            }
            manifest.pins.removeValue(forKey: id)
        }
    }
    @available(*, noasync, message: "Use pendingHistoryPinsAsync from asynchronous contexts")
    public func pendingHistoryPins() throws -> [ConfidentialHistoryPin] {
        try locked {
            let manifest = try readManifest()
            let pins = try manifest.pins.sorted { $0.key < $1.key }.map { try loadPin($0.value) }
            try authority.checkCurrent()
            return pins
        }
    }
    private func roomRecord(_ r: Room) throws -> ConfidentialRoomRecord {
        guard r.generation > 0, r.marksGeneration > 0 else { throw ConfidentialVaultError.invalidInput }
        guard r.pending.count <= ConfidentialVaultBounds.maxPendingSendsCount else { throw ConfidentialVaultError.capacity }
        var total = 0
        for pending in r.pending {
            guard pending.blob.size >= 0, pending.blob.size <= ConfidentialVaultBounds.maxPendingSendItemBytes else { throw ConfidentialVaultError.capacity }
            total += pending.blob.size
            guard total <= ConfidentialVaultBounds.maxPendingSendsTotalBytes else { throw ConfidentialVaultError.capacity }
        }
        let req = try ConfidentialRoomCasRequest(scope: r.scope, expectedRoomGen: r.generation - 1,
            roomGen: r.generation, expectedMarksGen: r.marksGeneration - 1, marksGen: r.marksGeneration,
            epoch: r.epoch, cursor: r.cursor,
            checkpoint: readBlob(r.checkpoint, max: r.initial ? 12 + ConfidentialVaultBounds.maxKri1Bytes : ConfidentialVaultBounds.maxKrh1Bytes),
            marks: readBlob(r.marks, max: ConfidentialVaultBounds.maxRoomMarksBytes),
            pendingSends: r.pending.map { try .init(id: $0.id, ciphertext: readBlob($0.blob, max: ConfidentialVaultBounds.maxPendingSendItemBytes)) })
        try validateRoom(req, initial: r.initial)
        if let device = r.deviceAcknowledgement {
            guard r.initial, device.hostGen > 0, device.hostGen >= device.nativeGen,
                  device.checkpointSHA256.count == 32, device.httpRecordSHA256.count == 32 else {
                throw ConfidentialVaultError.invalidInput
            }
        }
        if let welcome = r.welcome {
            try ConfidentialVaultNamespace.validateID(welcome.envelopeID)
            guard welcome.digest.count == 32, welcome.sequence <= r.cursor else { throw ConfidentialVaultError.invalidInput }
        }
        return .init(request: req, welcome: r.welcome)
    }
    private func snapshot(_ manifest: Manifest) throws -> ConfidentialVaultSnapshot {
        let device: ConfidentialDeviceCasRequest?
        if let d = manifest.device {
            guard d.host > 0, d.host >= d.native else { throw ConfidentialVaultError.invalidInput }
            device = try ConfidentialDeviceCasRequest(expectedHostGen: d.host - 1, newHostGen: d.host,
                expectedDeviceNativeGen: d.native, newNativeGen: d.native,
                kmve1: readBlob(d.kmve1, max: ConfidentialVaultBounds.maxKmve1Bytes),
                checkpoint: readBlob(d.checkpoint, max: ConfidentialVaultBounds.maxDeviceCheckpointBytes),
                httpRecord: readBlob(d.http, max: ConfidentialVaultBounds.maxDeviceHttpRecordBytes))
            if let device { try validateDevice(device) }
        } else { device = nil }
        var rooms: [String: ConfidentialRoomRecord] = [:]
        for (id, room) in manifest.rooms {
            guard id == room.scope.roomID else { throw ConfidentialVaultError.invalidInput }
            rooms[id] = try roomRecord(room)
        }
        return .init(device: device, rooms: rooms)
    }
    @available(*, noasync, message: "Use loadSnapshotAsync from asynchronous contexts")
    public func loadSnapshot() throws -> ConfidentialVaultSnapshot {
        try locked {
            let manifest = try readManifest()
            let result = try snapshot(manifest)
            for pin in manifest.pins.values {
                try validatePin(loadPin(pin))
                if let room = pin.committedRoom { _ = try roomRecord(room) }
            }
            try collectOrphans(manifest)
            try authority.checkCurrent()
            return result
        }
    }
    private func collectOrphans(_ manifest: Manifest) throws {
        var live = Set<String>()
        func keep(_ blob: Blob) { live.insert(blob.digest + ".blob") }
        if let d = manifest.device { keep(d.kmve1); keep(d.checkpoint); keep(d.http) }
        for r in manifest.rooms.values {
            keep(r.checkpoint); keep(r.marks)
            for p in r.pending { keep(p.blob) }
        }
        for pin in manifest.pins.values {
            keep(pin.history)
            live.insert(Self.hex(pin.metadata.checkpointSHA256) + ".blob")
            if let room = pin.committedRoom {
                keep(room.checkpoint); keep(room.marks)
                for pending in room.pending { keep(pending.blob) }
            }
        }
        for name in try FileManager.default.contentsOfDirectory(atPath: directory.path) {
            if name.contains(".tmp.") || (name.hasSuffix(".blob") && !live.contains(name)) {
                guard unlink(directory.appendingPathComponent(name).path) == 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
            }
        }
    }
    @available(*, noasync, message: "Use teardownAndWipeAsync from asynchronous contexts")
    public func teardownAndWipe(authority: ConfidentialAuthorityToken, custody: ConfidentialHostSecretCustody) throws {
        authority.invalidate(.teardown)
        self.authority.invalidate(.teardown)
        do {
            try locked(allowTeardown: true) {
                // A failed/interrupted wipe must continue blocking unlock after restart.
                let marker = try writeTemporary(Data([1]), target: tombstone)
                defer { _ = unlink(marker.path) }
                guard rename(marker.path, tombstone.path) == 0 else { throw ConfidentialVaultError.teardownIncomplete }
                let rootFD = open(root.path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
                guard rootFD >= 0 else { throw ConfidentialVaultError.teardownIncomplete }
                defer { _ = close(rootFD) }
                try syncFile(rootFD)
                var failed = false
                for name in try FileManager.default.contentsOfDirectory(atPath: directory.path) {
                    do { try FileManager.default.removeItem(at: directory.appendingPathComponent(name)) } catch { failed = true }
                }
                do { try custody.wipeCustody(vaultId: vaultId) } catch { failed = true }
                guard !failed, try FileManager.default.contentsOfDirectory(atPath: directory.path).isEmpty else {
                    throw ConfidentialVaultError.teardownIncomplete
                }
                try syncDirectory(required: true)
                guard unlink(tombstone.path) == 0 else { throw ConfidentialVaultError.teardownIncomplete }
                try syncFile(rootFD)
            }
        } catch { throw ConfidentialVaultError.teardownIncomplete }
    }

    /// Non-blocking entry points for concurrency callers. The synchronous APIs also dispatch I/O,
    /// but wait for completion and are unavailable directly from asynchronous contexts.
    public static func openAsync(vaultId: String, baseDirectory: URL? = nil,
                                 authority: ConfidentialAuthorityToken) async throws -> AtomicConfidentialVaultStore {
        try await ConfidentialVaultExecutor().run {
            try AtomicConfidentialVaultStore(vaultId: vaultId, baseDirectory: baseDirectory, authority: authority)
        }
    }
    public func loadSnapshotAsync() async throws -> ConfidentialVaultSnapshot {
        try await asyncExecutor.run { try self.loadSnapshot() }
    }
    public func compareAndSwapDeviceAsync(_ req: ConfidentialDeviceCasRequest) async throws -> ConfidentialDeviceAck {
        try await asyncExecutor.run { try self.compareAndSwapDevice(req) }
    }
    public func restoreDeviceAsync(_ req: ConfidentialDeviceCasRequest) async throws -> ConfidentialDeviceAck {
        try await asyncExecutor.run { try self.restoreDevice(req) }
    }
    public func compareAndSwapInitialRoomAsync(_ req: ConfidentialInitialRoomCasRequest) async throws -> ConfidentialCasOutcome {
        try await asyncExecutor.run { try self.compareAndSwapInitialRoom(req) }
    }
    public func compareAndSwapRoomAsync(_ req: ConfidentialRoomCasRequest) async throws -> ConfidentialCasOutcome {
        try await asyncExecutor.run { try self.compareAndSwapRoom(req) }
    }
    public func pinHistoryAsync(_ pin: ConfidentialHistoryPin) async throws {
        try await asyncExecutor.run { try self.pinHistory(pin) }
    }
    public func verifyHistoryPinAsync(_ pin: ConfidentialHistoryPin, ack: ConfidentialCasAck) async throws -> Bool {
        try await asyncExecutor.run { try self.verifyHistoryPin(pin, ack: ack) }
    }
    public func retireHistoryPinAsync(_ pin: ConfidentialHistoryPin, ack: ConfidentialCasAck, visiblePageDurable: Bool) async throws {
        try await asyncExecutor.run { try self.retireHistoryPin(pin, ack: ack, visiblePageDurable: visiblePageDurable) }
    }
    public func discardUncommittedHistoryPinAsync(_ pin: ConfidentialHistoryPin) async throws {
        try await asyncExecutor.run { try self.discardUncommittedHistoryPin(pin) }
    }
    public func pendingHistoryPinsAsync() async throws -> [ConfidentialHistoryPin] {
        try await asyncExecutor.run { try self.pendingHistoryPins() }
    }
    public func teardownAndWipeAsync(authority: ConfidentialAuthorityToken, custody: ConfidentialHostSecretCustody) async throws {
        try await asyncExecutor.run { try self.teardownAndWipe(authority: authority, custody: custody) }
    }
}
