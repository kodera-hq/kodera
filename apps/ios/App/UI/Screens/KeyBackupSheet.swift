import Darwin
import Foundation
import KoderaAuth
import KoderaClient
import KoderaDomain
import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// Exportable opaque backup document for `.fileExporter`.
struct KeyBackupDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.data] }
    let data: Data

    init(data: Data) {
        self.data = data
    }

    init(configuration: ReadConfiguration) throws {
        self.data = configuration.file.regularFileContents ?? Data()
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}

/// Summary of an active server-stored backup presented in `KeyBackupSheet`.
struct KeyBackupRemoteSummary: Equatable, Sendable {
    let revision: UInt64
    let kdfKind: ConfidentialKvkb1KdfKind
    let publishedAt: String
}

/// Snapshot of local + server backup availability loaded when opening the sheet.
struct KeyBackupStatusSnapshot: Equatable, Sendable {
    let hasLocalVault: Bool
    let remoteBackup: KeyBackupRemoteSummary?
}

/// Output of sealing a backup prior to server publication or local export.
struct KeyBackupSealedResult: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    let capsuleData: Data
    let revision: UInt64
    let formattedRecoveryKey: String?
    let idempotencyKey: String

    init(
        capsuleData: Data,
        revision: UInt64,
        formattedRecoveryKey: String?,
        idempotencyKey: String = ""
    ) {
        self.capsuleData = capsuleData
        self.revision = revision
        self.formattedRecoveryKey = formattedRecoveryKey
        self.idempotencyKey = idempotencyKey
    }

    var description: String { "[redacted]" }
    var debugDescription: String { "[redacted]" }
    var customMirror: Mirror { Mirror(self, children: []) }
}

/// Pure-Swift service boundary used by `KeyBackupModel` (backed by `ConfidentialKeyBackupCoordinator` or test doubles).
protocol KeyBackupService: Sendable {
    func fetchStatus() async -> Result<KeyBackupStatusSnapshot, ConfidentialKeyBackupError>
    func sealRecoveryKey() async -> Result<KeyBackupSealedResult, ConfidentialKeyBackupError>
    func sealPassphrase(_ passphrase: String) async -> Result<KeyBackupSealedResult, ConfidentialKeyBackupError>
    func publishPending() async -> Result<KeyBackupRemoteSummary, ConfidentialKeyBackupError>
    func deleteServerBackup() async -> Result<UInt64?, ConfidentialKeyBackupError>
    func restoreFromServer(secret: ConfidentialRestoreSecretInput) async -> Result<Void, ConfidentialKeyBackupError>
    func restoreFromImportedData(_ data: Data, secret: ConfidentialRestoreSecretInput) async -> Result<Void, ConfidentialKeyBackupError>
    func clearPendingResealSecret()
    func discardPendingBackup(matchingIdempotencyKey expectedKey: String?) async
    func currentPendingExportData() async -> Data?
}

extension KeyBackupService {
    func clearPendingResealSecret() {}
    func discardPendingBackup(matchingIdempotencyKey expectedKey: String?) async {}
    func discardPendingBackup() async { await discardPendingBackup(matchingIdempotencyKey: nil) }
    func currentPendingExportData() async -> Data? { nil }
}

/// Thread-safe holder for the transient secret needed to re-seal once on `409 X-Kodera-Next-Backup-Epoch`,
/// bound to the sealed backup's `Idempotency-Key` so an earlier publish completion never clears a newer secret.
private final class PendingResealSecretBox: @unchecked Sendable {
    private let lock = NSLock()
    private var entry: (idempotencyKey: String, secret: ConfidentialResealSecret)?

    func store(_ next: ConfidentialResealSecret, idempotencyKey: String) {
        lock.withLock {
            if case let .recoveryKey(previous)? = entry?.secret {
                previous.zeroize()
            }
            entry = (idempotencyKey: idempotencyKey, secret: next)
        }
    }

    /// Returns a per-attempt copy bound to its `idempotencyKey` so retryable publish failures (e.g. 503/network)
    /// preserve the ability to auto-reseal on a subsequent manual retry that hits 409.
    func peekCopy() -> (idempotencyKey: String, secret: ConfidentialResealSecret)? {
        lock.withLock {
            guard let entry else { return nil }
            switch entry.secret {
            case let .recoveryKey(bytes):
                var copied = bytes.withUnsafeBytes { Data($0) }
                defer {
                    copied.withUnsafeMutableBytes { raw in
                        if let base = raw.baseAddress { _ = memset_s(base, raw.count, 0, raw.count) }
                    }
                }
                guard let cloned = try? ConfidentialSecretBytes(copied) else { return nil }
                return (idempotencyKey: entry.idempotencyKey, secret: .recoveryKey(cloned))
            case let .passphrase(phrase, iterations):
                return (idempotencyKey: entry.idempotencyKey, secret: .passphrase(phrase, iterations: iterations))
            }
        }
    }

    func rebind(from oldKey: String, to newKey: String) {
        lock.withLock {
            guard let current = entry, current.idempotencyKey == oldKey else { return }
            entry = (idempotencyKey: newKey, secret: current.secret)
        }
    }

    func clear(matchingIdempotencyKey expectedKey: String? = nil) {
        lock.withLock {
            if let expectedKey, entry?.idempotencyKey != expectedKey {
                return
            }
            if case let .recoveryKey(previous)? = entry?.secret {
                previous.zeroize()
            }
            entry = nil
        }
    }

    deinit {
        clear()
    }
}

/// Default adapter bridging `ConfidentialKeyBackupCoordinator` to `KeyBackupService`.
struct CoordinatorKeyBackupService: KeyBackupService {
    let coordinator: ConfidentialKeyBackupCoordinator
    private let pendingResealBox = PendingResealSecretBox()

    init(coordinator: ConfidentialKeyBackupCoordinator) {
        self.coordinator = coordinator
    }

    func clearPendingResealSecret() {
        pendingResealBox.clear()
    }

    func discardPendingBackup(matchingIdempotencyKey expectedKey: String?) async {
        pendingResealBox.clear(matchingIdempotencyKey: expectedKey)
        await coordinator.discardPendingBackup(matchingIdempotencyKey: expectedKey)
    }

    func currentPendingExportData() async -> Data? {
        await coordinator.currentPendingSnapshot()?.capsule
    }

    func fetchStatus() async -> Result<KeyBackupStatusSnapshot, ConfidentialKeyBackupError> {
        let hasVault: Bool
        if let snapshot = try? await coordinator.store.loadSnapshotAsync() {
            hasVault = snapshot.device != nil
        } else {
            hasVault = false
        }
        do {
            let remote = try await coordinator.fetchServerBackup()
            let summary = remote.map {
                KeyBackupRemoteSummary(
                    revision: $0.metadata.backupEpoch,
                    kdfKind: ConfidentialKvkb1KdfKind(rawValue: $0.metadata.kdfKind) ?? .recoveryKey,
                    publishedAt: $0.metadata.publishedAt
                )
            }
            return .success(KeyBackupStatusSnapshot(hasLocalVault: hasVault, remoteBackup: summary))
        } catch {
            return .failure(error)
        }
    }

    func sealRecoveryKey() async -> Result<KeyBackupSealedResult, ConfidentialKeyBackupError> {
        pendingResealBox.clear()
        do {
            let prepared = try await coordinator.sealWithRecoveryKey()
            if let formatted = prepared.formattedRecoveryKey,
               var parsed = try? Kvkb1.parseRecoveryKey(formatted) {
                defer {
                    parsed.withUnsafeMutableBytes { raw in
                        if let base = raw.baseAddress { _ = memset_s(base, raw.count, 0, raw.count) }
                    }
                }
                if let secretBytes = try? ConfidentialSecretBytes(parsed) {
                    pendingResealBox.store(.recoveryKey(secretBytes), idempotencyKey: prepared.idempotencyKey)
                }
            }
            return .success(KeyBackupSealedResult(
                capsuleData: prepared.sealed.capsule,
                revision: prepared.sealed.backupEpoch,
                formattedRecoveryKey: prepared.formattedRecoveryKey,
                idempotencyKey: prepared.idempotencyKey
            ))
        } catch {
            pendingResealBox.clear()
            return .failure(error)
        }
    }

    func sealPassphrase(_ passphrase: String) async -> Result<KeyBackupSealedResult, ConfidentialKeyBackupError> {
        pendingResealBox.clear()
        do {
            let prepared = try await coordinator.sealWithPassphrase(passphrase)
            pendingResealBox.store(
                .passphrase(passphrase, iterations: Kvkb1.minPassphraseIterations),
                idempotencyKey: prepared.idempotencyKey
            )
            return .success(KeyBackupSealedResult(
                capsuleData: prepared.sealed.capsule,
                revision: prepared.sealed.backupEpoch,
                formattedRecoveryKey: nil,
                idempotencyKey: prepared.idempotencyKey
            ))
        } catch {
            pendingResealBox.clear()
            return .failure(error)
        }
    }

    func publishPending() async -> Result<KeyBackupRemoteSummary, ConfidentialKeyBackupError> {
        let peeked = pendingResealBox.peekCopy()
        let attemptSecret = peeked?.secret
        let expectedKey = peeked?.idempotencyKey
        defer {
            if case let .recoveryKey(secretBytes) = attemptSecret {
                secretBytes.zeroize()
            }
        }
        do {
            let meta = try await coordinator.publishPendingBackup(
                expectedIdempotencyKey: expectedKey,
                resealSecret: attemptSecret
            )
            if let expectedKey {
                pendingResealBox.clear(matchingIdempotencyKey: expectedKey)
            }
            return .success(KeyBackupRemoteSummary(
                revision: meta.backupEpoch,
                kdfKind: ConfidentialKvkb1KdfKind(rawValue: meta.kdfKind) ?? .recoveryKey,
                publishedAt: meta.publishedAt
            ))
        } catch {
            // Preserve reseal secret across retryable failures (503/network) and rebind its key if a
            // 409 auto-reseal rotated the coordinator's pending capsule before the retryable failure.
            switch error {
            case .network, .serviceUnavailable:
                if let expectedKey {
                    if let snapshot = await coordinator.currentPendingSnapshot() {
                        if snapshot.idempotencyKey == expectedKey {
                            // Same pending capsule — preserve reseal secret for retry.
                        } else if snapshot.rotatedFromIdempotencyKey == expectedKey {
                            // Replaced via this publish's own 409 auto-reseal — rebind secret.
                            pendingResealBox.rebind(from: expectedKey, to: snapshot.idempotencyKey)
                        } else {
                            // Replaced by an unrelated concurrent seal — never bind A's secret to B.
                            pendingResealBox.clear(matchingIdempotencyKey: expectedKey)
                        }
                    } else {
                        pendingResealBox.clear(matchingIdempotencyKey: expectedKey)
                    }
                }
            default:
                if let expectedKey {
                    pendingResealBox.clear(matchingIdempotencyKey: expectedKey)
                }
            }
            return .failure(error)
        }
    }

    func deleteServerBackup() async -> Result<UInt64?, ConfidentialKeyBackupError> {
        do {
            let discarded = try await coordinator.deleteServerBackup()
            pendingResealBox.clear()
            return .success(discarded.nextBackupEpoch)
        } catch {
            return .failure(error)
        }
    }

    func restoreFromServer(secret: ConfidentialRestoreSecretInput) async -> Result<Void, ConfidentialKeyBackupError> {
        do {
            _ = try await coordinator.restoreFromServer(secretInput: secret)
            return .success(())
        } catch {
            return .failure(error)
        }
    }

    func restoreFromImportedData(_ data: Data, secret: ConfidentialRestoreSecretInput) async -> Result<Void, ConfidentialKeyBackupError> {
        do {
            _ = try await coordinator.restoreBackup(capsule: data, source: .file, secretInput: secret)
            return .success(())
        } catch {
            return .failure(error)
        }
    }
}

/// Fail-closed placeholder service used when key backup UI is opened in DEBUG before a live
/// device engine is attached.
struct UnavailableKeyBackupService: KeyBackupService {
    func fetchStatus() async -> Result<KeyBackupStatusSnapshot, ConfidentialKeyBackupError> { .failure(.relayDisabled) }
    func sealRecoveryKey() async -> Result<KeyBackupSealedResult, ConfidentialKeyBackupError> { .failure(.relayDisabled) }
    func sealPassphrase(_ passphrase: String) async -> Result<KeyBackupSealedResult, ConfidentialKeyBackupError> { .failure(.relayDisabled) }
    func publishPending() async -> Result<KeyBackupRemoteSummary, ConfidentialKeyBackupError> { .failure(.relayDisabled) }
    func deleteServerBackup() async -> Result<UInt64?, ConfidentialKeyBackupError> { .failure(.relayDisabled) }
    func restoreFromServer(secret: ConfidentialRestoreSecretInput) async -> Result<Void, ConfidentialKeyBackupError> { .failure(.relayDisabled) }
    func restoreFromImportedData(_ data: Data, secret: ConfidentialRestoreSecretInput) async -> Result<Void, ConfidentialKeyBackupError> { .failure(.relayDisabled) }
}

/// State & security-hygiene controller for `KeyBackupSheet`.
///
/// Enforces:
/// - Display-once recovery key with mandatory confirmation checkbox before publish/export/normal dismissal.
/// - Immediate clearing of passphrases and recovery keys on submit, dismiss, navigation, sign-out, or error.
/// - Pre-submit recovery-key checksum validation and passphrase UTF-16 bounds validation.
/// - Distinct error messaging for wrong secret (`authenticationFailed`) vs structural / fencing refusals.
/// - Release-build fail-closed gate clamping (`#if !DEBUG`).
@MainActor
final class KeyBackupModel: ObservableObject, Identifiable {
    enum Tab: String, CaseIterable, Equatable, Sendable {
        case create
        case restore
    }

    enum Mode: String, CaseIterable, Equatable, Sendable {
        case recoveryKey
        case passphrase
    }

    let id = UUID()
    let featureGate: ConfidentialRelayFeatureGate
    private let service: any KeyBackupService
    private let copyToClipboard: @MainActor (String) -> Void
    /// Monotonically incremented on every `clearSensitiveState()` (dismiss, navigation, sign-out,
    /// teardown) so any in-flight async seal/status task cannot repopulate sensitive UI state late.
    private var lifecycleGeneration: UInt64 = 0
    private var lastDiscardTask: Task<Void, Never>?

    @Published var activeTab: Tab = .create {
        didSet {
            if oldValue != activeTab {
                clearInputFieldsOnly()
            }
        }
    }
    @Published var mode: Mode = .recoveryKey {
        didSet {
            if oldValue != mode {
                clearInputFieldsOnly()
            }
        }
    }

    // Create / rotate inputs
    @Published var passphrase: String = ""
    @Published var confirmPassphrase: String = ""

    // Restore inputs
    @Published var restorePassphrase: String = ""
    @Published var restoreRecoveryKey: String = ""
    @Published private(set) var importedBackupData: Data? = nil

    // Display-once recovery key & confirmation gate
    @Published private(set) var displayedRecoveryKey: String? = nil
    @Published var hasConfirmedRecoveryKeySaved: Bool = false
    @Published private(set) var copiedNotice: Bool = false

    // Pending sealed capsule & server state
    @Published private(set) var hasPendingSealedBackup: Bool = false
    @Published private(set) var pendingExportData: Data? = nil
    @Published private(set) var hasLocalVault: Bool
    @Published private(set) var remoteBackup: KeyBackupRemoteSummary? = nil

    // Status & confirmation UI state
    @Published private(set) var isBusy: Bool = false
    @Published private(set) var statusBannerKey: String? = nil
    @Published private(set) var errorBannerKey: String? = nil
    @Published var showsDeleteConfirmation: Bool = false

    init(
        service: any KeyBackupService,
        hasLocalVault: Bool = false,
        remoteBackup: KeyBackupRemoteSummary? = nil,
        featureGate: ConfidentialRelayFeatureGate = ConfidentialRelayFeatureGate(),
        copyToClipboard: @escaping @MainActor (String) -> Void = KeyBackupModel.defaultCopyToClipboard
    ) {
        self.service = service
        self.hasLocalVault = hasLocalVault
        self.remoteBackup = remoteBackup
        #if DEBUG
        self.featureGate = featureGate
        #else
        _ = featureGate
        self.featureGate = .disabled
        #endif
        self.copyToClipboard = copyToClipboard
    }

    static func defaultCopyToClipboard(_ value: String) {
        let expiration = Date().addingTimeInterval(120)
        UIPasteboard.general.setItems(
            [[UIPasteboard.typeAutomatic: value]],
            options: [.localOnly: true, .expirationDate: expiration]
        )
    }

    // MARK: - Derived Gates

    var isAvailable: Bool { featureGate.isEnabled }

    var passphrasesMismatch: Bool {
        !confirmPassphrase.isEmpty && Data(passphrase.utf8) != Data(confirmPassphrase.utf8)
    }

    var isPassphraseValidForCreate: Bool {
        guard !passphrase.isEmpty, Data(passphrase.utf8) == Data(confirmPassphrase.utf8) else { return false }
        return (try? Kvkb1.validatePassphrase(passphrase)) != nil
    }

    var canCreateBackup: Bool {
        guard isAvailable, !isBusy, hasLocalVault else { return false }
        switch mode {
        case .recoveryKey:
            return true
        case .passphrase:
            return isPassphraseValidForCreate
        }
    }

    var canPublishPending: Bool {
        guard isAvailable, !isBusy, hasPendingSealedBackup else { return false }
        return displayedRecoveryKey == nil || hasConfirmedRecoveryKeySaved
    }

    var canExportPending: Bool {
        guard isAvailable, !isBusy, pendingExportData != nil else { return false }
        return displayedRecoveryKey == nil || hasConfirmedRecoveryKeySaved
    }

    /// Standard close/dismiss control requires confirming a displayed recovery key first.
    /// Forced lifecycle exits (sign-out, navigation away, sheet teardown) always call `clearSensitiveState()`.
    var canDismissNormally: Bool {
        guard !isBusy else { return false }
        return displayedRecoveryKey == nil || hasConfirmedRecoveryKeySaved
    }

    var canSubmitRestoreFromServer: Bool {
        isAvailable && !isBusy && !hasLocalVault && remoteBackup != nil && hasNonEmptyRestoreInput
    }

    var canSubmitRestoreFromFile: Bool {
        isAvailable && !isBusy && !hasLocalVault && importedBackupData != nil && hasNonEmptyRestoreInput
    }

    private var hasNonEmptyRestoreInput: Bool {
        switch mode {
        case .recoveryKey:
            return !restoreRecoveryKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        case .passphrase:
            return !restorePassphrase.isEmpty
        }
    }

    // MARK: - Actions

    func loadStatus() async {
        guard isAvailable else {
            errorBannerKey = "backup.error.unavailable"
            return
        }
        let generation = lifecycleGeneration
        isBusy = true
        errorBannerKey = nil
        let result = await service.fetchStatus()
        guard lifecycleGeneration == generation else { return }
        isBusy = false
        switch result {
        case let .success(snapshot):
            hasLocalVault = snapshot.hasLocalVault
            remoteBackup = snapshot.remoteBackup
            if !snapshot.hasLocalVault {
                activeTab = .restore
                if let remote = snapshot.remoteBackup {
                    mode = remote.kdfKind == .passphrase ? .passphrase : .recoveryKey
                }
            }
        case let .failure(error):
            errorBannerKey = Self.errorKey(for: error)
        }
    }

    func createBackup() async {
        guard canCreateBackup else { return }
        let generation = lifecycleGeneration
        errorBannerKey = nil
        statusBannerKey = nil
        displayedRecoveryKey = nil
        hasConfirmedRecoveryKeySaved = false
        copiedNotice = false
        hasPendingSealedBackup = false
        zeroizeAndClearPendingExport()

        switch mode {
        case .recoveryKey:
            isBusy = true
            let result = await service.sealRecoveryKey()
            guard lifecycleGeneration == generation else {
                if case let .success(sealed) = result {
                    let key = sealed.idempotencyKey.isEmpty ? nil : sealed.idempotencyKey
                    await service.discardPendingBackup(matchingIdempotencyKey: key)
                }
                return
            }
            isBusy = false
            switch result {
            case let .success(sealed):
                displayedRecoveryKey = sealed.formattedRecoveryKey
                hasConfirmedRecoveryKeySaved = false
                hasPendingSealedBackup = true
                pendingExportData = sealed.capsuleData
            case let .failure(error):
                clearSensitiveState()
                errorBannerKey = Self.errorKey(for: error)
            }
        case .passphrase:
            let candidate = passphrase
            // Clear passphrase text fields immediately on submit before awaiting async KDF/seal.
            passphrase = ""
            confirmPassphrase = ""
            guard (try? Kvkb1.validatePassphrase(candidate)) != nil else {
                errorBannerKey = "backup.error.invalid_secret_format"
                return
            }
            isBusy = true
            let result = await service.sealPassphrase(candidate)
            guard lifecycleGeneration == generation else {
                if case let .success(sealed) = result {
                    let key = sealed.idempotencyKey.isEmpty ? nil : sealed.idempotencyKey
                    await service.discardPendingBackup(matchingIdempotencyKey: key)
                }
                return
            }
            isBusy = false
            switch result {
            case let .success(sealed):
                displayedRecoveryKey = nil
                hasConfirmedRecoveryKeySaved = true
                hasPendingSealedBackup = true
                pendingExportData = sealed.capsuleData
            case let .failure(error):
                clearSensitiveState()
                errorBannerKey = Self.errorKey(for: error)
            }
        }
    }

    func copyDisplayedRecoveryKey() {
        guard let key = displayedRecoveryKey, !key.isEmpty else { return }
        copyToClipboard(key)
        copiedNotice = true
    }

    func hideDisplayedRecoveryKey() {
        guard hasConfirmedRecoveryKeySaved else { return }
        displayedRecoveryKey = nil
        copiedNotice = false
    }

    func publishPendingBackup() async {
        guard canPublishPending else { return }
        let generation = lifecycleGeneration
        // Immediately erase displayed recovery key as soon as publication begins so it never
        // remains visible across network calls or transient failures.
        displayedRecoveryKey = nil
        copiedNotice = false
        isBusy = true
        errorBannerKey = nil
        statusBannerKey = nil
        let result = await service.publishPending()
        guard lifecycleGeneration == generation else { return }
        switch result {
        case let .success(summary):
            isBusy = false
            remoteBackup = summary
            hasPendingSealedBackup = false
            displayedRecoveryKey = nil
            hasConfirmedRecoveryKeySaved = false
            copiedNotice = false
            zeroizeAndClearPendingExport()
            statusBannerKey = "backup.publish.success"
        case let .failure(error):
            displayedRecoveryKey = nil
            copiedNotice = false
            switch error {
            case .conflict, .invalidEpoch, .noPendingBackup:
                hasPendingSealedBackup = false
                hasConfirmedRecoveryKeySaved = false
                zeroizeAndClearPendingExport()
            case .network, .serviceUnavailable:
                if let refreshedExport = await service.currentPendingExportData() {
                    guard lifecycleGeneration == generation else { return }
                    zeroizeAndClearPendingExport()
                    pendingExportData = refreshedExport
                }
                guard lifecycleGeneration == generation else { return }
            default:
                break
            }
            isBusy = false
            errorBannerKey = Self.errorKey(for: error)
        }
    }

    func confirmDeleteServerBackup() async {
        guard isAvailable, !isBusy, remoteBackup != nil else { return }
        let generation = lifecycleGeneration
        showsDeleteConfirmation = false
        isBusy = true
        errorBannerKey = nil
        statusBannerKey = nil
        let result = await service.deleteServerBackup()
        guard lifecycleGeneration == generation else { return }
        isBusy = false
        switch result {
        case .success:
            remoteBackup = nil
            hasPendingSealedBackup = false
            displayedRecoveryKey = nil
            hasConfirmedRecoveryKeySaved = false
            copiedNotice = false
            zeroizeAndClearPendingExport()
            statusBannerKey = "backup.delete.success"
        case let .failure(error):
            errorBannerKey = Self.errorKey(for: error)
        }
    }

    func stageImportedBackup(_ data: Data?) {
        zeroizeAndClearImportedData()
        guard let data else { return }
        guard (Kvkb1.minCapsuleBytes...Kvkb1.maxFileCapsuleBytes).contains(data.count) else {
            errorBannerKey = "backup.error.invalid_backup"
            return
        }
        importedBackupData = data
        errorBannerKey = nil
    }

    func restoreFromServer() async {
        guard isAvailable, !isBusy else { return }
        if hasLocalVault {
            clearInputFieldsOnly()
            errorBannerKey = "backup.error.vault_exists"
            return
        }
        guard let secret = consumeValidatedRestoreInput() else { return }
        let generation = lifecycleGeneration
        isBusy = true
        errorBannerKey = nil
        statusBannerKey = nil
        let result = await service.restoreFromServer(secret: secret)
        guard lifecycleGeneration == generation else { return }
        isBusy = false
        switch result {
        case .success:
            hasLocalVault = true
            clearSensitiveState()
            statusBannerKey = "backup.restore.success"
        case let .failure(error):
            errorBannerKey = Self.errorKey(for: error)
        }
    }

    func restoreFromImportedFile() async {
        guard isAvailable, !isBusy else { return }
        if hasLocalVault {
            clearInputFieldsOnly()
            errorBannerKey = "backup.error.vault_exists"
            return
        }
        guard let data = importedBackupData else {
            errorBannerKey = "backup.error.invalid_backup"
            return
        }
        guard let secret = consumeValidatedRestoreInput() else { return }
        let generation = lifecycleGeneration
        isBusy = true
        errorBannerKey = nil
        statusBannerKey = nil
        let result = await service.restoreFromImportedData(data, secret: secret)
        guard lifecycleGeneration == generation else { return }
        isBusy = false
        switch result {
        case .success:
            hasLocalVault = true
            clearSensitiveState()
            statusBannerKey = "backup.restore.success"
        case let .failure(error):
            errorBannerKey = Self.errorKey(for: error)
        }
    }

    // MARK: - Lifecycle & Memory Hygiene

    func handleDismiss() {
        clearSensitiveState()
    }

    func handleNavigationAway() {
        clearSensitiveState()
    }

    func handleSignOut() {
        clearSensitiveState()
        remoteBackup = nil
        statusBannerKey = nil
        errorBannerKey = nil
    }

    func clearSensitiveState() {
        lifecycleGeneration &+= 1
        isBusy = false
        clearInputFieldsOnly()
        displayedRecoveryKey = nil
        hasConfirmedRecoveryKeySaved = false
        copiedNotice = false
        hasPendingSealedBackup = false
        showsDeleteConfirmation = false
        zeroizeAndClearPendingExport()
        zeroizeAndClearImportedData()
        service.clearPendingResealSecret()
        let service = self.service
        lastDiscardTask = Task {
            await service.discardPendingBackup()
        }
    }

    func waitForPendingDiscard() async {
        await lastDiscardTask?.value
    }

    // MARK: - Helpers

    private func consumeValidatedRestoreInput() -> ConfidentialRestoreSecretInput? {
        switch mode {
        case .recoveryKey:
            let trimmed = restoreRecoveryKey.trimmingCharacters(in: .whitespacesAndNewlines)
            restoreRecoveryKey = ""
            restorePassphrase = ""
            do {
                var parsed = try Kvkb1.parseRecoveryKey(trimmed)
                Self.zeroize(&parsed)
                return .recoveryKey(trimmed)
            } catch {
                errorBannerKey = "backup.error.invalid_recovery_key"
                return nil
            }
        case .passphrase:
            let candidate = restorePassphrase
            restorePassphrase = ""
            restoreRecoveryKey = ""
            do {
                var bytes = try Kvkb1.validatePassphrase(candidate)
                Self.zeroize(&bytes)
                return .passphrase(candidate)
            } catch {
                errorBannerKey = "backup.error.invalid_secret_format"
                return nil
            }
        }
    }

    private func clearInputFieldsOnly() {
        passphrase = ""
        confirmPassphrase = ""
        restorePassphrase = ""
        restoreRecoveryKey = ""
    }

    private func zeroizeAndClearPendingExport() {
        if var data = pendingExportData {
            Self.zeroize(&data)
        }
        pendingExportData = nil
    }

    private func zeroizeAndClearImportedData() {
        if var data = importedBackupData {
            Self.zeroize(&data)
        }
        importedBackupData = nil
    }

    private static func zeroize(_ data: inout Data) {
        guard !data.isEmpty else { return }
        data.withUnsafeMutableBytes { raw in
            if let base = raw.baseAddress {
                _ = memset_s(base, raw.count, 0, raw.count)
            }
        }
        data = Data()
    }

    static func errorKey(for error: ConfidentialKeyBackupError) -> String {
        switch error {
        case .authenticationFailed:
            return "backup.error.wrong_secret"
        case .vaultAlreadyExists:
            return "backup.error.vault_exists"
        case .restoreRequired, .staleOwnerTombstone:
            return "backup.error.fence_required"
        case .kdfKindMismatch(expected: .recoveryKey, supplied: _):
            return "backup.error.wrong_mode_recovery_key"
        case .kdfKindMismatch(expected: .passphrase, supplied: _):
            return "backup.error.wrong_mode_passphrase"
        case .capsuleBounds, .invalidMagic, .invalidHeader, .invalidPrincipal, .invalidEpoch,
             .invalidKdfParameters, .ciphertextTooShort, .organisationMismatch, .accountMismatch,
             .backupEpochMismatch, .protocolViolation, .scopeMismatch:
            return "backup.error.invalid_backup"
        case .invalidEncoding:
            return "backup.error.invalid_secret_format"
        case .conflict:
            return "backup.error.conflict"
        case .notFound:
            return "backup.error.not_found"
        case .network, .serviceUnavailable:
            return "backup.error.network"
        case .noPendingBackup, .relayDisabled, .authorityInvalidated, .forbidden, .deviceNotAdmitted,
             .signedOut, .signedOutNotWiped, .storage:
            return "backup.error.unavailable"
        }
    }
}

/// Modal sheet for creating, rotating, deleting, and restoring encrypted KVKB1 key backups.
struct KeyBackupSheet: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.scenePhase) private var scenePhase
    @ObservedObject var model: KeyBackupModel
    let onDismiss: () -> Void
    @State private var showsFileExporter = false
    @State private var showsFileImporter = false

    private var palette: KoderaTokens.Palette { kodera.resolvedPalette(for: colorScheme) }

    static func shouldShowRecoveryKey(scenePhase: ScenePhase) -> Bool {
        scenePhase == .active
    }

    var body: some View {
        KSheetContainer(
            title: NSLocalizedString("backup.sheet.title", comment: "Key backup sheet title"),
            onDismiss: model.canDismissNormally ? {
                model.handleDismiss()
                onDismiss()
            } : nil
        ) {
            if let statusKey = model.statusBannerKey {
                KBanner(Text(LocalizedStringKey(statusKey)), tone: .ok)
            }
            if let errorKey = model.errorBannerKey {
                KBanner(Text(LocalizedStringKey(errorKey)), tone: .error)
            }

            serverStatusCard

            Picker(
                NSLocalizedString("backup.sheet.title", comment: "Backup action mode"),
                selection: $model.activeTab
            ) {
                Text("backup.tab.create").tag(KeyBackupModel.Tab.create)
                Text("backup.tab.restore").tag(KeyBackupModel.Tab.restore)
            }
            .pickerStyle(.segmented)
            .disabled(model.isBusy)

            if model.activeTab == .create {
                createSection
            } else {
                restoreSection
            }
        }
        .kSheetChrome(detents: [.large])
        .interactiveDismissDisabled(!model.canDismissNormally)
        .task {
            await model.loadStatus()
        }
        .onDisappear {
            model.handleDismiss()
        }
        .fileExporter(
            isPresented: $showsFileExporter,
            document: model.pendingExportData.map(KeyBackupDocument.init(data:)),
            contentType: .data,
            defaultFilename: "kodera-key-backup.kvkb"
        ) { _ in }
        .fileImporter(
            isPresented: $showsFileImporter,
            allowedContentTypes: [.data],
            allowsMultipleSelection: false
        ) { result in
            guard case let .success(urls) = result, let url = urls.first else { return }
            let accessed = url.startAccessingSecurityScopedResource()
            defer { if accessed { url.stopAccessingSecurityScopedResource() } }
            guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
                  let size = (attrs[.size] as? NSNumber)?.intValue,
                  (Kvkb1.minCapsuleBytes...Kvkb1.maxFileCapsuleBytes).contains(size),
                  let bytes = try? Data(contentsOf: url, options: .mappedIfSafe),
                  bytes.count <= Kvkb1.maxFileCapsuleBytes else {
                model.stageImportedBackup(Data())
                return
            }
            model.stageImportedBackup(bytes)
        }
    }

    private var serverStatusCard: some View {
        KCard {
            if let remote = model.remoteBackup {
                Text(String(
                    format: NSLocalizedString("backup.status.server_active", comment: "Active server backup revision"),
                    remote.revision
                ))
                .koderaTextStyle(.callout)
                .foregroundStyle(palette.ink)

                Text(String(
                    format: NSLocalizedString("backup.status.server_updated", comment: "Server backup timestamp"),
                    remote.publishedAt
                ))
                .koderaTextStyle(.footnote)
                .foregroundStyle(palette.ink2)

                if model.showsDeleteConfirmation {
                    KBanner(Text("backup.delete.confirm_title"), tone: .warn)
                    Text("backup.delete.confirm_body")
                        .koderaTextStyle(.footnote)
                        .foregroundStyle(palette.ink2)
                    KButton(
                        Text("backup.delete.confirm_action"),
                        variant: .destructive,
                        isLoading: model.isBusy,
                        isEnabled: !model.isBusy,
                        fullWidth: true
                    ) {
                        Task { await model.confirmDeleteServerBackup() }
                    }
                    KButton(
                        Text("backup.delete.cancel"),
                        variant: .secondary,
                        isEnabled: !model.isBusy,
                        fullWidth: true
                    ) {
                        model.showsDeleteConfirmation = false
                    }
                } else {
                    KButton(
                        Text("backup.delete.action"),
                        variant: .destructive,
                        isEnabled: model.isAvailable && !model.isBusy,
                        fullWidth: true
                    ) {
                        model.showsDeleteConfirmation = true
                    }
                }
            } else {
                Text("backup.status.server_none")
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(palette.ink2)
            }
        }
    }

    private var createSection: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
            if !model.hasLocalVault {
                KBanner(Text("backup.create.no_local_identity"), tone: .info)
            }

            KCard {
                Text("backup.mode.label")
                    .koderaTextStyle(.caption)
                    .foregroundStyle(palette.ink2)

                Picker(
                    NSLocalizedString("backup.mode.label", comment: "Protection method"),
                    selection: $model.mode
                ) {
                    Text("backup.mode.recovery_key").tag(KeyBackupModel.Mode.recoveryKey)
                    Text("backup.mode.passphrase").tag(KeyBackupModel.Mode.passphrase)
                }
                .pickerStyle(.segmented)
                .disabled(model.isBusy)

                if model.mode == .recoveryKey {
                    Text("backup.create.recovery_help")
                        .koderaTextStyle(.footnote)
                        .foregroundStyle(palette.ink2)
                } else {
                    Text("backup.create.passphrase_help")
                        .koderaTextStyle(.footnote)
                        .foregroundStyle(palette.ink2)

                    SecureField(
                        NSLocalizedString("backup.create.passphrase_label", comment: "Passphrase input"),
                        text: $model.passphrase
                    )
                    .font(NativeTypography.body)
                    .textContentType(.newPassword)
                    .autocorrectionDisabled(true)
                    .textInputAutocapitalization(.never)
                    .disabled(model.isBusy || !model.hasLocalVault)

                    SecureField(
                        NSLocalizedString("backup.create.passphrase_confirm_label", comment: "Confirm passphrase"),
                        text: $model.confirmPassphrase
                    )
                    .font(NativeTypography.body)
                    .textContentType(.newPassword)
                    .autocorrectionDisabled(true)
                    .textInputAutocapitalization(.never)
                    .disabled(model.isBusy || !model.hasLocalVault)

                    if model.passphrasesMismatch {
                        KBanner(Text("backup.create.passphrase_mismatch"), tone: .warn)
                    }
                }

                KButton(
                    model.remoteBackup == nil ? Text("backup.create.action") : Text("backup.create.rotate_action"),
                    variant: .primary,
                    isLoading: model.isBusy,
                    isEnabled: model.canCreateBackup,
                    fullWidth: true
                ) {
                    Task { await model.createBackup() }
                }
            }

            if let displayedKey = model.displayedRecoveryKey {
                KCard {
                    Text("backup.recovery.display_label")
                        .koderaTextStyle(.caption)
                        .foregroundStyle(palette.ink2)

                    if Self.shouldShowRecoveryKey(scenePhase: scenePhase) {
                        Text(verbatim: displayedKey)
                            .koderaTextStyle(.mono)
                            .foregroundStyle(palette.ink)
                            .privacySensitive()
                            .fixedSize(horizontal: false, vertical: true)
                    } else {
                        Text("backup.recovery.hidden_background")
                            .koderaTextStyle(.footnote)
                            .foregroundStyle(palette.ink2)
                            .fixedSize(horizontal: false, vertical: true)
                    }

                    KButton(
                        Text("backup.recovery.copy"),
                        variant: .secondary,
                        isEnabled: !model.isBusy && Self.shouldShowRecoveryKey(scenePhase: scenePhase),
                        fullWidth: true,
                        action: model.copyDisplayedRecoveryKey
                    )

                    if model.copiedNotice {
                        KBanner(Text("backup.recovery.copied"), tone: .ok)
                    }

                    Toggle(isOn: $model.hasConfirmedRecoveryKeySaved) {
                        Text("backup.recovery.confirm_saved")
                            .koderaTextStyle(.footnote)
                            .foregroundStyle(palette.ink)
                    }
                    .disabled(model.isBusy)

                    KButton(
                        Text("backup.recovery.hide_key"),
                        variant: .tertiary,
                        isEnabled: model.hasConfirmedRecoveryKeySaved && !model.isBusy,
                        fullWidth: true,
                        action: model.hideDisplayedRecoveryKey
                    )
                }
            }

            if model.hasPendingSealedBackup {
                KButton(
                    Text("backup.publish.action"),
                    variant: .primary,
                    isLoading: model.isBusy,
                    isEnabled: model.canPublishPending,
                    fullWidth: true
                ) {
                    Task { await model.publishPendingBackup() }
                }

                if model.pendingExportData != nil {
                    KButton(
                        Text("backup.export.action"),
                        variant: .secondary,
                        isEnabled: model.canExportPending,
                        fullWidth: true
                    ) {
                        showsFileExporter = true
                    }
                }
            }
        }
    }

    private var restoreSection: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
            KBanner(Text("backup.restore.transfer_warning"), tone: .warn)

            if model.hasLocalVault {
                KBanner(Text("backup.error.vault_exists"), tone: .info)
            }

            KCard {
                Picker(
                    NSLocalizedString("backup.mode.label", comment: "Restore method"),
                    selection: $model.mode
                ) {
                    Text("backup.mode.recovery_key").tag(KeyBackupModel.Mode.recoveryKey)
                    Text("backup.mode.passphrase").tag(KeyBackupModel.Mode.passphrase)
                }
                .pickerStyle(.segmented)
                .disabled(model.isBusy || model.hasLocalVault)

                if model.mode == .recoveryKey {
                    SecureField(
                        NSLocalizedString("backup.restore.recovery_key_label", comment: "Recovery key input"),
                        text: $model.restoreRecoveryKey
                    )
                    .font(NativeTypography.body)
                    .autocorrectionDisabled(true)
                    .textInputAutocapitalization(.never)
                    .disabled(model.isBusy || model.hasLocalVault)
                } else {
                    SecureField(
                        NSLocalizedString("backup.restore.passphrase_label", comment: "Passphrase input"),
                        text: $model.restorePassphrase
                    )
                    .font(NativeTypography.body)
                    .autocorrectionDisabled(true)
                    .textInputAutocapitalization(.never)
                    .disabled(model.isBusy || model.hasLocalVault)
                }

                KButton(
                    Text("backup.restore.action_server"),
                    variant: .primary,
                    isLoading: model.isBusy,
                    isEnabled: model.canSubmitRestoreFromServer,
                    fullWidth: true
                ) {
                    Task { await model.restoreFromServer() }
                }

                KButton(
                    Text("backup.import.action"),
                    variant: .secondary,
                    isEnabled: model.isAvailable && !model.isBusy && !model.hasLocalVault,
                    fullWidth: true
                ) {
                    showsFileImporter = true
                }

                if model.importedBackupData != nil {
                    KButton(
                        Text("backup.restore.action_file"),
                        variant: .secondary,
                        isLoading: model.isBusy,
                        isEnabled: model.canSubmitRestoreFromFile,
                        fullWidth: true
                    ) {
                        Task { await model.restoreFromImportedFile() }
                    }
                }
            }
        }
    }
}
