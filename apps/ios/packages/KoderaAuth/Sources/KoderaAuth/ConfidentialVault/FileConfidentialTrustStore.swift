import Darwin
import Foundation
import KoderaClient
import KoderaDomain

/// Durable, crash-safe file-backed `ConfidentialTrustStore` storing pinned
/// `(deviceId -> masterKeyBase64)` entries scoped strictly to `(organisationId, membershipId, ownDeviceId)`.
///
/// Security invariants:
/// - Lazy initialization option (`init(lazyDirectory:)` / `init(lazyVaultStore:)`) so broken trust
///   storage never blocks coordinator construction or chat `sync()`, while trust/device actions fail loudly with `.storage`.
/// - Descriptor-anchored operations (`open(..., O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)`,
///   `fchmod`, `openat`, `renameat`, `unlinkat`, `fdopendir`) eliminating `lstat -> path` TOCTOU races.
/// - Exclusive advisory `flock` lock, `0700` dir / `0600` file POSIX permissions, strict `isExcludedFromBackup = true`,
///   and `FileProtectionType.completeUntilFirstUserAuthentication` on iOS.
/// - Atomic temp-file write + `F_FULLFSYNC`/`fsync` + `renameat` + directory `F_FULLFSYNC`.
/// - Never silently swallows read/corruption errors — throws `ConfidentialTrustStoreError.storage`
///   so `.keyChanged` is NEVER downgraded to `.unverifiedSigned`.
/// - Aligned production wipe (`wipeAllVaultTrustStoresSync`) covering `kodera-e2ee-vault/*/trust-pins`
///   as well as standalone `kodera-e2ee-trust`.
public actor FileConfidentialTrustStore: ConfidentialTrustStore {
    public static let directoryName = "kodera-e2ee-trust"
    public static let vaultSubdirectoryName = "trust-pins"
    public static let maxScopes = 128
    public static let maxPinsPerScope = 512
    public static let maxFileBytes = 2 * 1024 * 1024

    private static let pinsFilename = "pins.json"
    private static let lockFilename = ".pins.lock"

    private struct Manifest: Codable, Equatable {
        let version: Int
        var scopes: [String: [String: String]]
    }

    public let directory: URL
    private let authority: ConfidentialAuthorityToken?

    /// Eagerly validates and prepares `directory` (refusing symlinks and enforcing `0700` permissions).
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
        let dirFD = try Self.openOrCreateDirectoryFD(directory)
        _ = close(dirFD)
    }

    /// Lazily binds `directory` without touching the filesystem during construction so unreadable
    /// trust storage never blocks coordinator startup or chat `sync()`.
    public init(
        lazyDirectory directory: URL,
        authority: ConfidentialAuthorityToken? = nil
    ) {
        self.authority = authority
        self.directory = directory
    }

    /// Eagerly opens or creates a trust store scoped under an `AtomicConfidentialVaultStore` directory.
    public init(
        vaultStore: AtomicConfidentialVaultStore,
        authority: ConfidentialAuthorityToken
    ) throws {
        try self.init(
            directory: vaultStore.directory.appendingPathComponent(Self.vaultSubdirectoryName, isDirectory: true),
            authority: authority
        )
    }

    /// Lazily binds a trust store scoped under an `AtomicConfidentialVaultStore` directory
    /// without failing coordinator creation if the trust directory is temporarily broken.
    public init(
        lazyVaultStore vaultStore: AtomicConfidentialVaultStore,
        authority: ConfidentialAuthorityToken
    ) {
        self.init(
            lazyDirectory: vaultStore.directory.appendingPathComponent(Self.vaultSubdirectoryName, isDirectory: true),
            authority: authority
        )
    }

    /// Resolves the default Application Support standalone trust directory.
    public static func defaultApplicationSupportDirectory() throws -> URL {
        try defaultApplicationSupportBase().appendingPathComponent(directoryName, isDirectory: true)
    }

    /// Opens the default Application Support standalone trust store.
    public static func applicationSupport(authority: ConfidentialAuthorityToken? = nil) throws -> FileConfidentialTrustStore {
        try FileConfidentialTrustStore(directory: try defaultApplicationSupportDirectory(), authority: authority)
    }

    /// Synchronously wipes ALL production confidential trust stores under `baseDirectory`
    /// (defaults to Application Support):
    /// 1. Every vault-scoped `<base>/kodera-e2ee-vault/<vaultId>/trust-pins/` directory.
    /// 2. Any standalone `<base>/kodera-e2ee-trust/` directory.
    /// Uses `O_NOFOLLOW | O_DIRECTORY` descriptor-anchored enumeration and deletion.
    public static func wipeAllVaultTrustStoresSync(baseDirectory: URL? = nil) throws {
        let base: URL
        if let baseDirectory {
            guard baseDirectory.isFileURL else { throw ConfidentialTrustStoreError.invalidInput }
            base = baseDirectory
        } else {
            base = try defaultApplicationSupportBase()
        }

        var failed = false

        // 1. Wipe every vault-scoped `<base>/kodera-e2ee-vault/<vaultId>/trust-pins/`.
        let vaultRoot = base.appendingPathComponent(ConfidentialVaultNamespace.directoryName, isDirectory: true)
        let rootFD = open(vaultRoot.path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
        if rootFD >= 0 {
            defer { _ = close(rootFD) }
            do {
                let entries = try listDirectoryEntriesFD(rootFD)
                for name in entries where !name.hasPrefix(".") {
                    let vaultFD = openat(rootFD, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
                    if vaultFD < 0 {
                        let err = errno
                        // Ignore regular files (e.g. tombstones) or vanished entries; refuse symlinks/permission errors.
                        if err == ENOTDIR || err == ENOENT { continue }
                        failed = true
                        continue
                    }
                    defer { _ = close(vaultFD) }
                    let trustFD = openat(vaultFD, Self.vaultSubdirectoryName, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
                    if trustFD < 0 {
                        let err = errno
                        if err == ENOENT { continue }
                        failed = true
                        continue
                    }
                    defer { _ = close(trustFD) }
                    do {
                        try wipeOpenDirectoryFD(trustFD)
                    } catch {
                        failed = true
                    }
                }
            } catch {
                failed = true
            }
        } else if errno != ENOENT {
            failed = true
        }

        // 2. Also wipe any standalone `<base>/kodera-e2ee-trust/` directory if present.
        let standaloneDir = base.appendingPathComponent(directoryName, isDirectory: true)
        do {
            try wipeDirectorySync(standaloneDir)
        } catch {
            failed = true
        }

        if failed {
            throw ConfidentialTrustStoreError.storage
        }
    }

    /// Synchronously wipes all persisted trust pins inside `directory` using fd-anchored `O_NOFOLLOW | O_DIRECTORY` ops.
    /// Returns without creating `directory` if it does not exist.
    public static func wipeDirectorySync(_ directory: URL) throws {
        guard directory.isFileURL else { throw ConfidentialTrustStoreError.invalidInput }
        let dirFD = open(directory.path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
        if dirFD < 0 {
            if errno == ENOENT { return }
            throw ConfidentialTrustStoreError.storage
        }
        defer { _ = close(dirFD) }
        try wipeOpenDirectoryFD(dirFD)
    }

    /// Synchronously wipes all production trust stores (vault-scoped + standalone) under Application Support.
    public static func wipeDefaultApplicationSupportSync() throws {
        try wipeAllVaultTrustStoresSync(baseDirectory: nil)
    }

    // MARK: - ConfidentialTrustStore

    public func pinnedMasterKeys(for scope: ConfidentialTrustScope) async throws -> [String: String] {
        try checkAuthority()
        return try withLockedManifest(allowAfterInvalidation: false) { _, manifest in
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
        try withLockedManifest(allowAfterInvalidation: false) { dirFD, manifest in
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
            try persistManifest(manifest, dirFD: dirFD, allowAfterInvalidation: false)
        }
    }

    public func unpin(deviceId: String, scope: ConfidentialTrustScope) async throws {
        try checkAuthority()
        guard TrustPolicy.canonicalNonNilUUID(deviceId) else {
            throw ConfidentialTrustStoreError.invalidInput
        }
        try withLockedManifest(allowAfterInvalidation: false) { dirFD, manifest in
            let scopeKey = scope.storageKey
            guard var entries = manifest.scopes[scopeKey] else { return }
            entries.removeValue(forKey: deviceId)
            if entries.isEmpty {
                manifest.scopes.removeValue(forKey: scopeKey)
            } else {
                manifest.scopes[scopeKey] = entries
            }
            try persistManifest(manifest, dirFD: dirFD, allowAfterInvalidation: false)
        }
    }

    public func wipeScope(_ scope: ConfidentialTrustScope) async throws {
        // Wiping is explicitly permitted during teardown / revocation even after authority invalidation.
        // If directory doesn't exist yet (lazy init with no pins ever written), succeed cleanly.
        let probeFD = open(directory.path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
        if probeFD < 0 {
            if errno == ENOENT { return }
            throw ConfidentialTrustStoreError.storage
        }
        _ = close(probeFD)
        try withLockedManifest(allowAfterInvalidation: true) { dirFD, manifest in
            if manifest.scopes.removeValue(forKey: scope.storageKey) != nil {
                try persistManifest(manifest, dirFD: dirFD, allowAfterInvalidation: true)
            }
        }
    }

    public func wipeAll() async throws {
        try Self.wipeDirectorySync(directory)
    }

    // MARK: - Private Descriptor-Anchored Crash-Safe File Operations

    private func checkAuthority() throws {
        guard let authority else { return }
        do {
            try authority.checkCurrent()
        } catch {
            throw ConfidentialTrustStoreError.authorityInvalidated
        }
    }

    private static func defaultApplicationSupportBase() throws -> URL {
        do {
            return try FileManager.default.url(
                for: .applicationSupportDirectory,
                in: .userDomainMask,
                appropriateFor: nil,
                create: false
            )
        } catch {
            throw ConfidentialTrustStoreError.storage
        }
    }

    /// Opens `url` using descriptor-anchored `openat` / `mkdirat` / `fstat` / `fchmod` /
    /// `fsetxattr` / `F_SETPROTECTIONCLASS` calls (`O_NOFOLLOW | O_DIRECTORY | O_CLOEXEC`),
    /// anchoring traversal inside the deepest existing directory in the app container rather than
    /// opening `/` (which the iOS runtime sandbox can deny above the container). Refuses symlinks
    /// on the parent and target directories and every created component.
    private static func openOrCreateDirectoryFD(_ url: URL) throws -> Int32 {
        guard url.isFileURL else { throw ConfidentialTrustStoreError.invalidInput }
        var path = url.standardizedFileURL.path
        if path == "/var" || path.hasPrefix("/var/") {
            path = "/private" + path
        } else if path == "/tmp" || path.hasPrefix("/tmp/") {
            path = "/private" + path
        }
        guard path.hasPrefix("/"), path != "/" else { throw ConfidentialTrustStoreError.invalidInput }
        let components = path.split(separator: "/").map(String.init)
        guard !components.isEmpty else { throw ConfidentialTrustStoreError.invalidInput }

        // Anchor at the deepest existing ancestor strictly above the target (so the target itself
        // is always opened via `openat(parentFD, lastComponent, O_NOFOLLOW | O_DIRECTORY)` and
        // never opens `/` or ancestors above the app container).
        var anchorDepth = components.count - 1
        var curFD: Int32 = -1
        while anchorDepth >= 1 {
            let anchorPath = "/" + components[0..<anchorDepth].joined(separator: "/")
            let fd = open(anchorPath, O_RDONLY | O_DIRECTORY | O_NOFOLLOW_ANY | O_CLOEXEC)
            if fd >= 0 {
                curFD = fd
                break
            }
            if errno == ENOENT {
                anchorDepth -= 1
                continue
            }
            throw ConfidentialTrustStoreError.storage
        }
        guard curFD >= 0 else { throw ConfidentialTrustStoreError.storage }
        var anchorStat = stat()
        guard fstat(curFD, &anchorStat) == 0,
              (anchorStat.st_mode & S_IFMT) == S_IFDIR else {
            _ = close(curFD)
            throw ConfidentialTrustStoreError.storage
        }

        for index in anchorDepth..<components.count {
            let component = components[index]
            guard !component.isEmpty, component != ".", component != ".." else {
                _ = close(curFD)
                throw ConfidentialTrustStoreError.invalidInput
            }
            let isTarget = (index == components.count - 1)
            var nextFD = openat(curFD, component, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
            if nextFD < 0 {
                guard errno == ENOENT else {
                    _ = close(curFD)
                    throw ConfidentialTrustStoreError.storage
                }
                if mkdirat(curFD, component, 0o700) != 0 && errno != EEXIST {
                    _ = close(curFD)
                    throw ConfidentialTrustStoreError.storage
                }
                nextFD = openat(curFD, component, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
                guard nextFD >= 0 else {
                    _ = close(curFD)
                    throw ConfidentialTrustStoreError.storage
                }
                var createdStat = stat()
                guard fstat(nextFD, &createdStat) == 0,
                      (createdStat.st_mode & S_IFMT) == S_IFDIR,
                      fchmod(nextFD, 0o700) == 0 else {
                    _ = close(nextFD)
                    _ = close(curFD)
                    throw ConfidentialTrustStoreError.storage
                }
            } else {
                var existingStat = stat()
                guard fstat(nextFD, &existingStat) == 0,
                      (existingStat.st_mode & S_IFMT) == S_IFDIR else {
                    _ = close(nextFD)
                    _ = close(curFD)
                    throw ConfidentialTrustStoreError.storage
                }
            }
            _ = close(curFD)
            curFD = nextFD

            if isTarget {
                guard fchmod(curFD, 0o700) == 0 else {
                    _ = close(curFD)
                    throw ConfidentialTrustStoreError.storage
                }
                do {
                    try applyFileProtectionFD(curFD)
                    try excludeFromBackupFD(curFD)
                } catch {
                    _ = close(curFD)
                    throw error
                }
            }
        }
        return curFD
    }

    private static func listDirectoryEntriesFD(_ dirFD: Int32) throws -> [String] {
        let dupFD = dup(dirFD)
        guard dupFD >= 0 else { throw ConfidentialTrustStoreError.storage }
        guard let dirPtr = fdopendir(dupFD) else {
            _ = close(dupFD)
            throw ConfidentialTrustStoreError.storage
        }
        defer { _ = closedir(dirPtr) }
        rewinddir(dirPtr)
        var names: [String] = []
        while true {
            errno = 0
            guard let entry = readdir(dirPtr) else {
                if errno != 0 {
                    throw ConfidentialTrustStoreError.storage
                }
                break
            }
            let name = withUnsafePointer(to: &entry.pointee.d_name) { ptr in
                ptr.withMemoryRebound(to: CChar.self, capacity: Int(MAXNAMLEN) + 1) { cStr in
                    String(cString: cStr)
                }
            }
            if name == "." || name == ".." { continue }
            names.append(name)
        }
        return names
    }

    private static func wipeOpenDirectoryFD(_ dirFD: Int32) throws {
        let lockFD = openat(dirFD, lockFilename, O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0o600)
        guard lockFD >= 0 else { throw ConfidentialTrustStoreError.storage }
        defer { _ = close(lockFD) }
        guard fchmod(lockFD, 0o600) == 0 else { throw ConfidentialTrustStoreError.storage }
        try excludeFromBackupFD(lockFD)
        try applyFileProtectionFD(lockFD)
        while flock(lockFD, LOCK_EX) != 0 {
            guard errno == EINTR else { throw ConfidentialTrustStoreError.storage }
        }
        defer { _ = flock(lockFD, LOCK_UN) }

        let entries = try listDirectoryEntriesFD(dirFD)
        var failed = false
        for name in entries where name != lockFilename {
            if unlinkat(dirFD, name, 0) != 0 {
                let err = errno
                if err == ENOENT { continue }
                if err == EISDIR || err == EPERM {
                    if unlinkat(dirFD, name, AT_REMOVEDIR) != 0 && errno != ENOENT {
                        failed = true
                    }
                } else {
                    failed = true
                }
            }
        }
        try syncFD(dirFD)
        if failed {
            throw ConfidentialTrustStoreError.storage
        }
    }

    /// Binary plist encoding of `"com.apple.backupd"` used by Apple's `NSURLIsExcludedFromBackupKey`.
    private static let backupExcludeXattrName = "com.apple.metadata:com_apple_backup_excludeItem"
    private static let backupExcludePlistBytes: Data = {
        (try? PropertyListSerialization.data(
            fromPropertyList: "com.apple.backupd",
            format: .binary,
            options: 0
        )) ?? Data()
    }()

    /// Applies `FileProtectionType.completeUntilFirstUserAuthentication` (`PROTECTION_CLASS_C = 3`)
    /// directly on the open file descriptor on iOS (zero path lookup).
    private static func applyFileProtectionFD(_ fd: Int32) throws {
        #if os(iOS) && !targetEnvironment(simulator)
        // Class C: Complete Until First User Authentication (matching NSFileProtectionCompleteUntilFirstUserAuthentication).
        let classC: Int32 = 3
        guard fcntl(fd, F_SETPROTECTIONCLASS, classC) == 0 else {
            throw ConfidentialTrustStoreError.storage
        }
        #else
        _ = fd
        #endif
    }

    /// Sets `isExcludedFromBackup` directly on the open file descriptor via `fsetxattr` (zero path lookup).
    private static func excludeFromBackupFD(_ fd: Int32) throws {
        guard !backupExcludePlistBytes.isEmpty else {
            throw ConfidentialTrustStoreError.storage
        }
        let status = backupExcludePlistBytes.withUnsafeBytes { raw in
            fsetxattr(fd, backupExcludeXattrName, raw.baseAddress, raw.count, 0, 0)
        }
        guard status == 0 else {
            throw ConfidentialTrustStoreError.storage
        }
    }

    private static func syncFD(_ fd: Int32) throws {
        if fcntl(fd, F_FULLFSYNC) != 0 && fsync(fd) != 0 {
            throw ConfidentialTrustStoreError.storage
        }
    }

    private func withLockedManifest<T>(
        allowAfterInvalidation: Bool,
        _ body: (_ dirFD: Int32, _ manifest: inout Manifest) throws -> T
    ) throws -> T {
        if !allowAfterInvalidation { try checkAuthority() }
        let dirFD = try Self.openOrCreateDirectoryFD(directory)
        defer { _ = close(dirFD) }

        let lockFD = openat(dirFD, Self.lockFilename, O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0o600)
        guard lockFD >= 0 else { throw ConfidentialTrustStoreError.storage }
        defer { _ = close(lockFD) }
        guard fchmod(lockFD, 0o600) == 0 else { throw ConfidentialTrustStoreError.storage }
        while flock(lockFD, LOCK_EX) != 0 {
            guard errno == EINTR else { throw ConfidentialTrustStoreError.storage }
        }
        defer { _ = flock(lockFD, LOCK_UN) }

        try Self.excludeFromBackupFD(lockFD)
        try Self.applyFileProtectionFD(lockFD)

        if !allowAfterInvalidation { try checkAuthority() }
        var manifest = try readManifest(dirFD: dirFD)
        return try body(dirFD, &manifest)
    }

    private func readManifest(dirFD: Int32) throws -> Manifest {
        let fd = openat(dirFD, Self.pinsFilename, O_RDONLY | O_NOFOLLOW | O_CLOEXEC)
        if fd < 0 {
            if errno == ENOENT {
                return Manifest(version: 1, scopes: [:])
            }
            // Refuses symlinks (ELOOP), directories, permission errors, etc.
            throw ConfidentialTrustStoreError.storage
        }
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

    private func persistManifest(_ manifest: Manifest, dirFD: Int32, allowAfterInvalidation: Bool) throws {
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

        let tempName = "pins.json.tmp.\(UUID().uuidString)"
        let fd = openat(dirFD, tempName, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0o600)
        guard fd >= 0 else { throw ConfidentialTrustStoreError.storage }
        var renamed = false
        defer {
            _ = close(fd)
            if !renamed { _ = unlinkat(dirFD, tempName, 0) }
        }
        guard fchmod(fd, 0o600) == 0 else { throw ConfidentialTrustStoreError.storage }
        try bytes.withUnsafeBytes { raw in
            var offset = 0
            while offset < raw.count {
                let n = write(fd, raw.baseAddress!.advanced(by: offset), raw.count - offset)
                if n < 0 && errno == EINTR { continue }
                guard n > 0 else { throw ConfidentialTrustStoreError.storage }
                offset += n
            }
        }
        try Self.applyFileProtectionFD(fd)
        try Self.excludeFromBackupFD(fd)
        try Self.syncFD(fd)
        if !allowAfterInvalidation { try checkAuthority() }
        guard renameat(dirFD, tempName, dirFD, Self.pinsFilename) == 0 else {
            throw ConfidentialTrustStoreError.storage
        }
        renamed = true
        try Self.syncFD(dirFD)
        if !allowAfterInvalidation { try checkAuthority() }
    }
}
