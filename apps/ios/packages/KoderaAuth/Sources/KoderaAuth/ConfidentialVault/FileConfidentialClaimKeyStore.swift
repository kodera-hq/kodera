import Darwin
import Foundation
import KoderaClient
import KoderaDomain

/// Durable, crash-safe file-backed `ConfidentialClaimKeyStore` scoped under a G-05 vault directory.
///
/// Enforces:
/// - `ConfidentialAuthorityToken` liveness before lock acquisition, under lock, before atomic rename,
///   and after directory sync so callers never observe a committed slot after authority invalidation.
/// - Exclusive advisory `flock` lock, `O_NOFOLLOW | O_CLOEXEC`, `0600` file / `0700` dir permissions,
///   strict `isExcludedFromBackup = true` (never swallowed), and `F_FULLFSYNC` on temp file and directory.
/// - Exact persistence of `(idempotencyKey, signedRequestBody)` across process restarts.
/// - Non-optional expected-UUID matching on `settle(...)` and epoch pruning via `pruneEpochsBelow(...)`.
/// - Automatic cleanup during `AtomicConfidentialVaultStore.teardownAndWipe` (stored inside `vaultStore.directory/claim-slots/`).
public actor FileConfidentialClaimKeyStore: ConfidentialClaimKeyStore {
    public static let maxSlots = 512
    public static let maxFileBytes = 2 * 1024 * 1024
    public static let maxSignedClaimBodyBytes = 4_096

    private struct StoredSlot: Codable, Equatable {
        let idempotencyKey: String
        let signedRequestBodyBase64: String
    }

    private struct Manifest: Codable, Equatable {
        let version: Int
        var slots: [String: StoredSlot]
    }

    public let directory: URL
    private let fileURL: URL
    private let lockURL: URL
    private let authority: ConfidentialAuthorityToken
    private let generator: @Sendable () -> String

    public init(
        vaultDirectory: URL,
        authority: ConfidentialAuthorityToken,
        generator: @escaping @Sendable () -> String = { UUID().uuidString.lowercased() }
    ) throws {
        guard vaultDirectory.isFileURL else { throw ConfidentialVaultError.invalidInput }
        try authority.checkCurrent()
        self.authority = authority
        self.generator = generator
        self.directory = vaultDirectory.appendingPathComponent("claim-slots", isDirectory: true)
        self.fileURL = directory.appendingPathComponent("slots.json")
        self.lockURL = directory.appendingPathComponent(".slots.lock")
        try Self.ensureDirectory(directory)
    }

    public init(
        vaultStore: AtomicConfidentialVaultStore,
        authority: ConfidentialAuthorityToken,
        generator: @escaping @Sendable () -> String = { UUID().uuidString.lowercased() }
    ) throws {
        try self.init(vaultDirectory: vaultStore.directory, authority: authority, generator: generator)
    }

    public func retainedClaim(
        roomId: String,
        targetDeviceId: String,
        epoch: UInt64
    ) async throws -> ConfidentialRetainedClaim? {
        try checkAuthority()
        let key = try Self.slotKey(roomId: roomId, targetDeviceId: targetDeviceId, epoch: epoch)
        return try withLockedManifest { manifest in
            guard let stored = manifest.slots[key] else { return nil }
            return try Self.decodeSlot(stored)
        }
    }

    public func retainClaim(
        roomId: String,
        targetDeviceId: String,
        epoch: UInt64,
        sign: @Sendable () async throws -> Data
    ) async throws -> ConfidentialRetainedClaim {
        try checkAuthority()
        let key = try Self.slotKey(roomId: roomId, targetDeviceId: targetDeviceId, epoch: epoch)

        if let existing = try withLockedManifest({ manifest -> ConfidentialRetainedClaim? in
            guard let stored = manifest.slots[key] else { return nil }
            return try Self.decodeSlot(stored)
        }) {
            return existing
        }

        let candidateKey = generator()
        guard TrustPolicy.canonicalNonNilUUID(candidateKey) else {
            throw ConfidentialCoordinatorError.storage
        }
        let body = try await sign()
        guard (2...Self.maxSignedClaimBodyBytes).contains(body.count) else {
            throw ConfidentialCoordinatorError.invalidInput
        }
        try checkAuthority()

        return try withLockedManifest { manifest in
            if let existing = manifest.slots[key] {
                return try Self.decodeSlot(existing)
            }
            guard manifest.slots.count < Self.maxSlots else {
                throw ConfidentialCoordinatorError.storage
            }
            let stored = StoredSlot(
                idempotencyKey: candidateKey,
                signedRequestBodyBase64: body.base64EncodedString()
            )
            manifest.slots[key] = stored
            try persistManifest(manifest)
            return ConfidentialRetainedClaim(idempotencyKey: candidateKey, signedRequestBody: body)
        }
    }

    public func settle(
        roomId: String,
        targetDeviceId: String,
        epoch: UInt64,
        expectedKey: UUID
    ) async {
        let canonicalExpected = expectedKey.uuidString.lowercased()
        guard TrustPolicy.canonicalNonNilUUID(canonicalExpected),
              (try? authority.checkCurrent()) != nil,
              let key = try? Self.slotKey(roomId: roomId, targetDeviceId: targetDeviceId, epoch: epoch) else {
            return
        }
        _ = try? withLockedManifest { manifest in
            guard let existing = manifest.slots[key],
                  existing.idempotencyKey == canonicalExpected else {
                return
            }
            manifest.slots.removeValue(forKey: key)
            try persistManifest(manifest)
        }
    }

    public func pruneEpochsBelow(roomId: String, minEpoch: UInt64) async {
        guard TrustPolicy.canonicalNonNilUUID(roomId),
              minEpoch <= ConfidentialCanonicalJSON.maxSafeInteger,
              (try? authority.checkCurrent()) != nil else {
            return
        }
        _ = try? withLockedManifest { manifest in
            let prefix = "\(roomId):"
            var removed = false
            for slotKey in Array(manifest.slots.keys) where slotKey.hasPrefix(prefix) {
                let parts = slotKey.split(separator: ":", omittingEmptySubsequences: false)
                if parts.count == 3, let slotEpoch = UInt64(parts[2]), slotEpoch < minEpoch {
                    manifest.slots.removeValue(forKey: slotKey)
                    removed = true
                }
            }
            if removed {
                try persistManifest(manifest)
            }
        }
    }

    // MARK: - Private Crash-Safe File Operations

    private func checkAuthority() throws {
        do {
            try authority.checkCurrent()
        } catch {
            throw ConfidentialCoordinatorError.authorityInvalidated
        }
    }

    private static func slotKey(roomId: String, targetDeviceId: String, epoch: UInt64) throws -> String {
        guard TrustPolicy.canonicalNonNilUUID(roomId),
              TrustPolicy.canonicalNonNilUUID(targetDeviceId),
              epoch <= ConfidentialCanonicalJSON.maxSafeInteger else {
            throw ConfidentialCoordinatorError.invalidInput
        }
        return "\(roomId):\(targetDeviceId):\(epoch)"
    }

    private static func decodeSlot(_ stored: StoredSlot) throws -> ConfidentialRetainedClaim {
        guard TrustPolicy.canonicalNonNilUUID(stored.idempotencyKey),
              let body = Data(base64Encoded: stored.signedRequestBodyBase64),
              (2...maxSignedClaimBodyBytes).contains(body.count),
              body.base64EncodedString() == stored.signedRequestBodyBase64 else {
            throw ConfidentialCoordinatorError.storage
        }
        return ConfidentialRetainedClaim(idempotencyKey: stored.idempotencyKey, signedRequestBody: body)
    }

    private static func ensureDirectory(_ url: URL) throws {
        var info = stat()
        if lstat(url.path, &info) == 0 {
            guard (info.st_mode & S_IFMT) == S_IFDIR else { throw ConfidentialVaultError.hostStorageUnavailable }
        } else {
            guard errno == ENOENT else { throw ConfidentialVaultError.hostStorageUnavailable }
            try FileManager.default.createDirectory(
                at: url,
                withIntermediateDirectories: true,
                attributes: [.posixPermissions: 0o700]
            )
        }
        guard chmod(url.path, 0o700) == 0 else { throw ConfidentialVaultError.hostStorageUnavailable }
        try excludeFromBackup(url)
    }

    private static func excludeFromBackup(_ url: URL) throws {
        var mutable = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try mutable.setResourceValues(values)
    }

    private static func syncFD(_ fd: Int32) throws {
        if fcntl(fd, F_FULLFSYNC) != 0 && fsync(fd) != 0 {
            throw ConfidentialCoordinatorError.storage
        }
    }

    private func syncDirectory() throws {
        let fd = open(directory.path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
        guard fd >= 0 else { throw ConfidentialCoordinatorError.storage }
        defer { _ = close(fd) }
        try Self.syncFD(fd)
    }

    private func withLockedManifest<T>(_ body: (inout Manifest) throws -> T) throws -> T {
        try checkAuthority()
        let fd = open(lockURL.path, O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0o600)
        guard fd >= 0 else { throw ConfidentialCoordinatorError.storage }
        defer { _ = close(fd) }
        while flock(fd, LOCK_EX) != 0 {
            guard errno == EINTR else { throw ConfidentialCoordinatorError.storage }
        }
        defer { _ = flock(fd, LOCK_UN) }
        do {
            try Self.excludeFromBackup(lockURL)
        } catch {
            throw ConfidentialCoordinatorError.storage
        }
        try checkAuthority()
        var manifest = try readManifest()
        return try body(&manifest)
    }

    private func readManifest() throws -> Manifest {
        var info = stat()
        if lstat(fileURL.path, &info) != 0 {
            guard errno == ENOENT else { throw ConfidentialCoordinatorError.storage }
            return Manifest(version: 1, slots: [:])
        }
        let fd = open(fileURL.path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC)
        guard fd >= 0 else { throw ConfidentialCoordinatorError.storage }
        defer { _ = close(fd) }
        var st = stat()
        guard fstat(fd, &st) == 0,
              (st.st_mode & S_IFMT) == S_IFREG,
              st.st_size >= 0,
              st.st_size <= Self.maxFileBytes else {
            throw ConfidentialCoordinatorError.storage
        }
        var data = Data(count: Int(st.st_size))
        try data.withUnsafeMutableBytes { raw in
            var offset = 0
            while offset < raw.count {
                let n = read(fd, raw.baseAddress!.advanced(by: offset), raw.count - offset)
                if n < 0 && errno == EINTR { continue }
                guard n > 0 else { throw ConfidentialCoordinatorError.storage }
                offset += n
            }
        }
        guard let manifest = try? JSONDecoder().decode(Manifest.self, from: data),
              manifest.version == 1,
              manifest.slots.count <= Self.maxSlots else {
            throw ConfidentialCoordinatorError.storage
        }
        return manifest
    }

    private func persistManifest(_ manifest: Manifest) throws {
        try checkAuthority()
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let bytes: Data
        do {
            bytes = try encoder.encode(manifest)
        } catch {
            throw ConfidentialCoordinatorError.storage
        }
        guard bytes.count <= Self.maxFileBytes else {
            throw ConfidentialCoordinatorError.storage
        }

        let tempURL = directory.appendingPathComponent("slots.json.tmp.\(UUID().uuidString)")
        let fd = open(tempURL.path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0o600)
        guard fd >= 0 else { throw ConfidentialCoordinatorError.storage }
        var renamed = false
        defer {
            _ = close(fd)
            if !renamed { _ = unlink(tempURL.path) }
        }
        try bytes.withUnsafeBytes { raw in
            var offset = 0
            while offset < raw.count {
                let n = write(fd, raw.baseAddress!.advanced(by: offset), raw.count - offset)
                if n < 0 && errno == EINTR { continue }
                guard n > 0 else { throw ConfidentialCoordinatorError.storage }
                offset += n
            }
        }
        do {
            try Self.excludeFromBackup(tempURL)
        } catch {
            throw ConfidentialCoordinatorError.storage
        }
        try Self.syncFD(fd)
        // Re-check authority immediately before the atomic rename and again after directory sync.
        try checkAuthority()
        guard rename(tempURL.path, fileURL.path) == 0 else {
            throw ConfidentialCoordinatorError.storage
        }
        renamed = true
        try syncDirectory()
        try checkAuthority()
    }
}
