import Darwin
import Foundation
import KoderaClient
import KoderaDomain

/// Durable, crash-safe file-backed `ConfidentialTrustStore` storing pinned
/// `(deviceId -> masterKeyBase64)` entries scoped strictly to `(organisationId, membershipId, ownDeviceId)`.
///
/// Security invariants:
/// - Exclusive advisory `flock` lock, `O_NOFOLLOW | O_CLOEXEC` symlink refusal on every path.
/// - `0700` directory / `0600` file POSIX permissions, strict `isExcludedFromBackup = true`.
/// - `FileProtectionType.completeUntilFirstUserAuthentication` on iOS.
/// - Atomic temp-file write + `F_FULLFSYNC`/`fsync` + `rename` + directory sync.
/// - Never silently swallows read/corruption errors — throws `ConfidentialTrustStoreError.storage`
///   so `.keyChanged` is NEVER downgraded to `.unverifiedSigned`.
/// - Complete wipe via `wipeScope(_:)` and `wipeAll()` / `wipeAllSync()`.
public actor FileConfidentialTrustStore: ConfidentialTrustStore {
    public static let directoryName = "kodera-e2ee-trust"
    public static let vaultSubdirectoryName = "trust-pins"
    public static let maxScopes = 128
    public static let maxPinsPerScope = 512
    public static let maxFileBytes = 2 * 1024 * 1024

    private struct Manifest: Codable, Equatable {
        let version: Int
        var scopes: [String: [String: String]]
    }

    public let directory: URL
    private let fileURL: URL
    private let lockURL: URL
    private let authority: ConfidentialAuthorityToken?

    /// Opens or creates a trust store inside `directory` (refusing symlinks and enforcing `0700` permissions).
    public init(
        directory: URL,
        authority: ConfidentialAuthorityToken? = nil
    ) throws {
        guard directory.isFileURL else { throw ConfidentialTrustStoreError.invalidInput }
        if let authority {
            do { try authority.checkCurrent() } catch { throw ConfidentialTrustStoreError.authorityInvalidated }
        }
        self.authority = authority
        self.directory = directory
        self.fileURL = directory.appendingPathComponent("pins.json")
        self.lockURL = directory.appendingPathComponent(".pins.lock")
        try Self.ensureDirectory(directory)
    }

    /// Opens or creates a trust store scoped under an `AtomicConfidentialVaultStore` directory
    /// so `teardownAndWipe` removes it atomically alongside the vault.
    public init(
        vaultStore: AtomicConfidentialVaultStore,
        authority: ConfidentialAuthorityToken
    ) throws {
        try self.init(
            directory: vaultStore.directory.appendingPathComponent(Self.vaultSubdirectoryName, isDirectory: true),
            authority: authority
        )
    }

    /// Resolves the default Application Support trust store directory for app-level sign-out / erasure wipe.
    public static func defaultApplicationSupportDirectory() throws -> URL {
        let appSupport: URL
        do {
            appSupport = try FileManager.default.url(
                for: .applicationSupportDirectory,
                in: .userDomainMask,
                appropriateFor: nil,
                create: false
            )
        } catch {
            throw ConfidentialTrustStoreError.storage
        }
        return appSupport.appendingPathComponent(directoryName, isDirectory: true)
    }

    /// Opens the default Application Support trust store.
    public static func applicationSupport(authority: ConfidentialAuthorityToken? = nil) throws -> FileConfidentialTrustStore {
        let dir = try defaultApplicationSupportDirectory()
        return try FileConfidentialTrustStore(directory: dir, authority: authority)
    }

    /// Synchronously wipes all persisted trust pins inside `directory` (safe for sign-out / erasure paths).
    /// Returns without creating the directory if it does not exist.
    public static func wipeDirectorySync(_ directory: URL) throws {
        guard directory.isFileURL else { throw ConfidentialTrustStoreError.invalidInput }
        var info = stat()
        if lstat(directory.path, &info) != 0 {
            if errno == ENOENT { return }
            throw ConfidentialTrustStoreError.storage
        }
        guard (info.st_mode & S_IFMT) == S_IFDIR else {
            throw ConfidentialTrustStoreError.storage
        }

        let lockURL = directory.appendingPathComponent(".pins.lock")
        let fd = open(lockURL.path, O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0o600)
        guard fd >= 0 else { throw ConfidentialTrustStoreError.storage }
        defer { _ = close(fd) }
        while flock(fd, LOCK_EX) != 0 {
            guard errno == EINTR else { throw ConfidentialTrustStoreError.storage }
        }
        defer { _ = flock(fd, LOCK_UN) }

        let entries: [String]
        do {
            entries = try FileManager.default.contentsOfDirectory(atPath: directory.path)
        } catch {
            throw ConfidentialTrustStoreError.storage
        }
        var failed = false
        for name in entries where name != ".pins.lock" {
            let itemPath = directory.appendingPathComponent(name).path
            if unlink(itemPath) != 0 && errno != ENOENT {
                do {
                    try FileManager.default.removeItem(atPath: itemPath)
                } catch {
                    failed = true
                }
            }
        }
        try syncDirectoryFD(directory)
        if failed {
            throw ConfidentialTrustStoreError.storage
        }
    }

    /// Synchronously wipes the default Application Support trust store if present.
    public static func wipeDefaultApplicationSupportSync() throws {
        let dir = try defaultApplicationSupportDirectory()
        try wipeDirectorySync(dir)
    }

    // MARK: - ConfidentialTrustStore

    public func pinnedMasterKeys(for scope: ConfidentialTrustScope) async throws -> [String: String] {
        try checkAuthority()
        return try withLockedManifest(allowAfterInvalidation: false) { manifest in
            manifest.scopes[scope.storageKey] ?? [:]
        }
    }

    public func pin(deviceId: String, masterKeyBase64: String, scope: ConfidentialTrustScope) async throws {
        try checkAuthority()
        guard TrustPolicy.canonicalNonNilUUID(deviceId),
              deviceId != scope.ownDeviceId,
              ConfidentialDiscoveryVerifier.decodeCanonicalBase64(masterKeyBase64, exactBytes: 32) != nil else {
            throw ConfidentialTrustStoreError.invalidInput
        }
        try withLockedManifest(allowAfterInvalidation: false) { manifest in
            let scopeKey = scope.storageKey
            var entries = manifest.scopes[scopeKey] ?? [:]
            if manifest.scopes[scopeKey] == nil && manifest.scopes.count >= Self.maxScopes {
                throw ConfidentialTrustStoreError.storage
            }
            if entries[deviceId] == nil && entries.count >= Self.maxPinsPerScope {
                throw ConfidentialTrustStoreError.storage
            }
            entries[deviceId] = masterKeyBase64
            manifest.scopes[scopeKey] = entries
            try persistManifest(manifest, allowAfterInvalidation: false)
        }
    }

    public func unpin(deviceId: String, scope: ConfidentialTrustScope) async throws {
        try checkAuthority()
        guard TrustPolicy.canonicalNonNilUUID(deviceId) else {
            throw ConfidentialTrustStoreError.invalidInput
        }
        try withLockedManifest(allowAfterInvalidation: false) { manifest in
            let scopeKey = scope.storageKey
            guard var entries = manifest.scopes[scopeKey] else { return }
            entries.removeValue(forKey: deviceId)
            if entries.isEmpty {
                manifest.scopes.removeValue(forKey: scopeKey)
            } else {
                manifest.scopes[scopeKey] = entries
            }
            try persistManifest(manifest, allowAfterInvalidation: false)
        }
    }

    public func wipeScope(_ scope: ConfidentialTrustScope) async throws {
        // Wiping is explicitly permitted during teardown / revocation even after authority invalidation.
        try withLockedManifest(allowAfterInvalidation: true, allowCorruptReset: false) { manifest in
            if manifest.scopes.removeValue(forKey: scope.storageKey) != nil {
                try persistManifest(manifest, allowAfterInvalidation: true)
            }
        }
    }

    public func wipeAll() async throws {
        try Self.wipeDirectorySync(directory)
    }

    // MARK: - Private Crash-Safe File Operations

    private func checkAuthority() throws {
        guard let authority else { return }
        do {
            try authority.checkCurrent()
        } catch {
            throw ConfidentialTrustStoreError.authorityInvalidated
        }
    }

    private static func ensureDirectory(_ url: URL) throws {
        let parent = url.deletingLastPathComponent()
        var parentInfo = stat()
        if lstat(parent.path, &parentInfo) == 0 {
            guard (parentInfo.st_mode & S_IFMT) == S_IFDIR else {
                throw ConfidentialTrustStoreError.storage
            }
        } else if errno == ENOENT {
            do {
                try FileManager.default.createDirectory(
                    at: parent,
                    withIntermediateDirectories: true,
                    attributes: [.posixPermissions: 0o700]
                )
            } catch {
                throw ConfidentialTrustStoreError.storage
            }
        } else {
            throw ConfidentialTrustStoreError.storage
        }

        var info = stat()
        if lstat(url.path, &info) == 0 {
            guard (info.st_mode & S_IFMT) == S_IFDIR else {
                throw ConfidentialTrustStoreError.storage
            }
        } else {
            guard errno == ENOENT else { throw ConfidentialTrustStoreError.storage }
            do {
                try FileManager.default.createDirectory(
                    at: url,
                    withIntermediateDirectories: false,
                    attributes: [.posixPermissions: 0o700]
                )
            } catch {
                throw ConfidentialTrustStoreError.storage
            }
        }
        guard chmod(url.path, 0o700) == 0 else { throw ConfidentialTrustStoreError.storage }
        try applyFileProtection(url)
        try excludeFromBackup(url)
    }

    private static func applyFileProtection(_ url: URL) throws {
        #if os(iOS)
        do {
            try FileManager.default.setAttributes(
                [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
                ofItemAtPath: url.path
            )
        } catch {
            throw ConfidentialTrustStoreError.storage
        }
        #else
        _ = url
        #endif
    }

    private static func excludeFromBackup(_ url: URL) throws {
        var mutable = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        do {
            try mutable.setResourceValues(values)
        } catch {
            throw ConfidentialTrustStoreError.storage
        }
    }

    private static func syncFD(_ fd: Int32) throws {
        if fcntl(fd, F_FULLFSYNC) != 0 && fsync(fd) != 0 {
            throw ConfidentialTrustStoreError.storage
        }
    }

    private static func syncDirectoryFD(_ directory: URL) throws {
        let fd = open(directory.path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
        guard fd >= 0 else { throw ConfidentialTrustStoreError.storage }
        defer { _ = close(fd) }
        try syncFD(fd)
    }

    private func withLockedManifest<T>(
        allowAfterInvalidation: Bool,
        allowCorruptReset: Bool = false,
        _ body: (inout Manifest) throws -> T
    ) throws -> T {
        if !allowAfterInvalidation { try checkAuthority() }
        let fd = open(lockURL.path, O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0o600)
        guard fd >= 0 else { throw ConfidentialTrustStoreError.storage }
        defer { _ = close(fd) }
        while flock(fd, LOCK_EX) != 0 {
            guard errno == EINTR else { throw ConfidentialTrustStoreError.storage }
        }
        defer { _ = flock(fd, LOCK_UN) }
        try Self.excludeFromBackup(lockURL)
        try Self.applyFileProtection(lockURL)
        if !allowAfterInvalidation { try checkAuthority() }
        var manifest: Manifest
        do {
            manifest = try readManifest()
        } catch {
            if allowCorruptReset {
                manifest = Manifest(version: 1, scopes: [:])
            } else {
                throw error
            }
        }
        return try body(&manifest)
    }

    private func readManifest() throws -> Manifest {
        var info = stat()
        if lstat(fileURL.path, &info) != 0 {
            guard errno == ENOENT else { throw ConfidentialTrustStoreError.storage }
            return Manifest(version: 1, scopes: [:])
        }
        // Refuse symlinks and non-regular files explicitly.
        guard (info.st_mode & S_IFMT) == S_IFREG else {
            throw ConfidentialTrustStoreError.storage
        }
        let fd = open(fileURL.path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC)
        guard fd >= 0 else { throw ConfidentialTrustStoreError.storage }
        defer { _ = close(fd) }
        var st = stat()
        guard fstat(fd, &st) == 0,
              (st.st_mode & S_IFMT) == S_IFREG,
              st.st_size >= 0,
              st.st_size <= Self.maxFileBytes else {
            throw ConfidentialTrustStoreError.storage
        }
        var data = Data(count: Int(st.st_size))
        try data.withUnsafeMutableBytes { raw in
            var offset = 0
            while offset < raw.count {
                let n = read(fd, raw.baseAddress!.advanced(by: offset), raw.count - offset)
                if n < 0 && errno == EINTR { continue }
                guard n > 0 else { throw ConfidentialTrustStoreError.storage }
                offset += n
            }
        }
        guard let manifest = try? JSONDecoder().decode(Manifest.self, from: data),
              manifest.version == 1,
              manifest.scopes.count <= Self.maxScopes else {
            throw ConfidentialTrustStoreError.storage
        }
        // Validate every stored scope and pin so tampered/corrupted records fail closed with `.storage`.
        for (scopeKey, pins) in manifest.scopes {
            let parts = scopeKey.split(separator: ":", omittingEmptySubsequences: false)
            guard parts.count == 3,
                  TrustPolicy.canonicalNonNilUUID(String(parts[0])),
                  TrustPolicy.canonicalNonNilUUID(String(parts[1])),
                  TrustPolicy.canonicalNonNilUUID(String(parts[2])),
                  pins.count <= Self.maxPinsPerScope else {
                throw ConfidentialTrustStoreError.storage
            }
            let ownDeviceId = String(parts[2])
            for (deviceId, masterKeyBase64) in pins {
                guard TrustPolicy.canonicalNonNilUUID(deviceId),
                      deviceId != ownDeviceId,
                      ConfidentialDiscoveryVerifier.decodeCanonicalBase64(masterKeyBase64, exactBytes: 32) != nil else {
                    throw ConfidentialTrustStoreError.storage
                }
            }
        }
        return manifest
    }

    private func persistManifest(_ manifest: Manifest, allowAfterInvalidation: Bool) throws {
        if !allowAfterInvalidation { try checkAuthority() }
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let bytes: Data
        do {
            bytes = try encoder.encode(manifest)
        } catch {
            throw ConfidentialTrustStoreError.storage
        }
        guard bytes.count <= Self.maxFileBytes else {
            throw ConfidentialTrustStoreError.storage
        }

        let tempURL = directory.appendingPathComponent("pins.json.tmp.\(UUID().uuidString)")
        let fd = open(tempURL.path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0o600)
        guard fd >= 0 else { throw ConfidentialTrustStoreError.storage }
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
                guard n > 0 else { throw ConfidentialTrustStoreError.storage }
                offset += n
            }
        }
        try Self.applyFileProtection(tempURL)
        try Self.excludeFromBackup(tempURL)
        try Self.syncFD(fd)
        if !allowAfterInvalidation { try checkAuthority() }
        guard rename(tempURL.path, fileURL.path) == 0 else {
            throw ConfidentialTrustStoreError.storage
        }
        renamed = true
        try Self.syncDirectoryFD(directory)
        if !allowAfterInvalidation { try checkAuthority() }
    }
}
