import Foundation
import KoderaAuth
import KoderaClient
import KoderaDomain
import SwiftUI
import XCTest
@testable import Kodera

@MainActor
final class KeyBackupSheetAppTests: XCTestCase {
    private final class StubKeyBackupService: KeyBackupService, @unchecked Sendable {
        private let lock = NSLock()
        var statusResult: Result<KeyBackupStatusSnapshot, ConfidentialKeyBackupError> = .success(
            KeyBackupStatusSnapshot(hasLocalVault: true, remoteBackup: nil)
        )
        var sealRecoveryResult: Result<KeyBackupSealedResult, ConfidentialKeyBackupError> = .failure(.relayDisabled)
        var sealPassphraseResult: Result<KeyBackupSealedResult, ConfidentialKeyBackupError> = .failure(.relayDisabled)
        var publishResult: Result<KeyBackupRemoteSummary, ConfidentialKeyBackupError> = .failure(.relayDisabled)
        var deleteResult: Result<UInt64?, ConfidentialKeyBackupError> = .success(2)
        var restoreServerResult: Result<Void, ConfidentialKeyBackupError> = .success(())
        var restoreFileResult: Result<Void, ConfidentialKeyBackupError> = .success(())

        private(set) var sealPassphraseCalls: [String] = []
        private(set) var publishCalls = 0
        private(set) var deleteCalls = 0
        private(set) var restoreServerCalls: [ConfidentialRestoreSecretInput] = []
        private(set) var restoreFileCalls: [(Data, ConfidentialRestoreSecretInput)] = []

        func fetchStatus() async -> Result<KeyBackupStatusSnapshot, ConfidentialKeyBackupError> {
            lock.withLock { statusResult }
        }

        func sealRecoveryKey() async -> Result<KeyBackupSealedResult, ConfidentialKeyBackupError> {
            lock.withLock { sealRecoveryResult }
        }

        func sealPassphrase(_ passphrase: String) async -> Result<KeyBackupSealedResult, ConfidentialKeyBackupError> {
            lock.withLock {
                sealPassphraseCalls.append(passphrase)
                return sealPassphraseResult
            }
        }

        func publishPending() async -> Result<KeyBackupRemoteSummary, ConfidentialKeyBackupError> {
            lock.withLock {
                publishCalls += 1
                return publishResult
            }
        }

        func deleteServerBackup() async -> Result<UInt64?, ConfidentialKeyBackupError> {
            lock.withLock {
                deleteCalls += 1
                return deleteResult
            }
        }

        func restoreFromServer(secret: ConfidentialRestoreSecretInput) async -> Result<Void, ConfidentialKeyBackupError> {
            lock.withLock {
                restoreServerCalls.append(secret)
                return restoreServerResult
            }
        }

        func restoreFromImportedData(_ data: Data, secret: ConfidentialRestoreSecretInput) async -> Result<Void, ConfidentialKeyBackupError> {
            lock.withLock {
                restoreFileCalls.append((data, secret))
                return restoreFileResult
            }
        }
    }

    private var enabledGate: ConfidentialRelayFeatureGate {
        ConfidentialRelayFeatureGate(
            buildChannel: .debug,
            environment: { key in
                key == ConfidentialRelayFeatureGate.environmentVariable ? "true" : nil
            }
        )
    }

    private func validFormattedRecoveryKey() throws -> String {
        try Kvkb1.formatRecoveryKey(Data((0..<32).map { UInt8(($0 * 11 + 3) & 0xff) }))
    }

    func testRecoveryKeyDisplayOnceMandatoryConfirmationAndCopyGate() async throws {
        let formatted = try validFormattedRecoveryKey()
        let service = StubKeyBackupService()
        service.sealRecoveryResult = .success(KeyBackupSealedResult(
            capsuleData: Data(repeating: 0xab, count: 64),
            revision: 1,
            formattedRecoveryKey: formatted
        ))
        service.publishResult = .success(KeyBackupRemoteSummary(
            revision: 1,
            kdfKind: .recoveryKey,
            publishedAt: "2026-12-17T17:20:00Z"
        ))

        var copiedValues: [String] = []
        let model = KeyBackupModel(
            service: service,
            hasLocalVault: true,
            featureGate: enabledGate,
            copyToClipboard: { copiedValues.append($0) }
        )

        await model.createBackup()
        XCTAssertEqual(model.displayedRecoveryKey, formatted)
        XCTAssertFalse(model.hasConfirmedRecoveryKeySaved)
        XCTAssertTrue(model.hasPendingSealedBackup)

        // Before confirming checkbox: publish, export, hide, and normal dismissal are all blocked.
        XCTAssertFalse(model.canPublishPending)
        XCTAssertFalse(model.canExportPending)
        XCTAssertFalse(model.canDismissNormally)
        model.hideDisplayedRecoveryKey()
        XCTAssertEqual(model.displayedRecoveryKey, formatted)

        // Copying records clipboard value and notice.
        model.copyDisplayedRecoveryKey()
        XCTAssertEqual(copiedValues, [formatted])
        XCTAssertTrue(model.copiedNotice)

        // Checking mandatory confirmation unlocks publish, export, and normal dismissal.
        model.hasConfirmedRecoveryKeySaved = true
        XCTAssertTrue(model.canPublishPending)
        XCTAssertTrue(model.canExportPending)
        XCTAssertTrue(model.canDismissNormally)

        // Publishing succeeds and clears the displayed recovery key from state.
        await model.publishPendingBackup()
        XCTAssertEqual(service.publishCalls, 1)
        XCTAssertNil(model.displayedRecoveryKey)
        XCTAssertFalse(model.hasPendingSealedBackup)
        XCTAssertEqual(model.remoteBackup?.revision, 1)
        XCTAssertEqual(model.statusBannerKey, "backup.publish.success")
    }

    func testDisplayedRecoveryKeyAndInputsWipeOnDismissNavigationSignOutAndError() async throws {
        let formatted = try validFormattedRecoveryKey()
        let service = StubKeyBackupService()
        service.sealRecoveryResult = .success(KeyBackupSealedResult(
            capsuleData: Data(repeating: 0xcd, count: 64),
            revision: 1,
            formattedRecoveryKey: formatted
        ))

        let model = KeyBackupModel(service: service, hasLocalVault: true, featureGate: enabledGate)
        await model.createBackup()
        model.passphrase = "SensitivePassphrase12"
        model.confirmPassphrase = "SensitivePassphrase12"
        model.restorePassphrase = "RestorePassphrase12"
        model.restoreRecoveryKey = formatted
        model.stageImportedBackup(Data(repeating: 0xef, count: 64))

        // Dismiss wipes everything immediately.
        model.handleDismiss()
        XCTAssertNil(model.displayedRecoveryKey)
        XCTAssertEqual(model.passphrase, "")
        XCTAssertEqual(model.confirmPassphrase, "")
        XCTAssertEqual(model.restorePassphrase, "")
        XCTAssertEqual(model.restoreRecoveryKey, "")
        XCTAssertNil(model.pendingExportData)
        XCTAssertNil(model.importedBackupData)

        // Sign-out wipes displayed key and remote metadata.
        await model.createBackup()
        XCTAssertNotNil(model.displayedRecoveryKey)
        model.handleSignOut()
        XCTAssertNil(model.displayedRecoveryKey)
        XCTAssertNil(model.remoteBackup)

        // Navigation away wipes displayed key.
        await model.createBackup()
        XCTAssertNotNil(model.displayedRecoveryKey)
        model.handleNavigationAway()
        XCTAssertNil(model.displayedRecoveryKey)

        // Create error wipes displayed key and sets error banner.
        service.sealRecoveryResult = .failure(.network)
        await model.createBackup()
        XCTAssertNil(model.displayedRecoveryKey)
        XCTAssertEqual(model.errorBannerKey, "backup.error.network")
    }

    func testPassphraseValidationAndImmediateClearingOnSubmitAndDismiss() async throws {
        let service = StubKeyBackupService()
        service.sealPassphraseResult = .success(KeyBackupSealedResult(
            capsuleData: Data(repeating: 0x12, count: 64),
            revision: 1,
            formattedRecoveryKey: nil
        ))

        let model = KeyBackupModel(service: service, hasLocalVault: true, featureGate: enabledGate)
        model.mode = .passphrase

        // Short passphrase (<12 UTF-16) rejected.
        model.passphrase = "too-short"
        model.confirmPassphrase = "too-short"
        XCTAssertFalse(model.canCreateBackup)

        // Mismatched confirmation flagged and blocked.
        model.passphrase = "LongEnoughPassphrase12"
        model.confirmPassphrase = "DifferentPassphrase12"
        XCTAssertTrue(model.passphrasesMismatch)
        XCTAssertFalse(model.canCreateBackup)

        // Matching valid passphrase enables submit and clears fields immediately on submit.
        model.confirmPassphrase = "LongEnoughPassphrase12"
        XCTAssertFalse(model.passphrasesMismatch)
        XCTAssertTrue(model.canCreateBackup)

        await model.createBackup()
        XCTAssertEqual(service.sealPassphraseCalls, ["LongEnoughPassphrase12"])
        XCTAssertEqual(model.passphrase, "")
        XCTAssertEqual(model.confirmPassphrase, "")
        XCTAssertTrue(model.hasPendingSealedBackup)
        XCTAssertTrue(model.canPublishPending)

        // Dismiss also clears unsent passphrase fields.
        model.passphrase = "UnsentPassphrase12"
        model.confirmPassphrase = "UnsentPassphrase12"
        model.handleDismiss()
        XCTAssertEqual(model.passphrase, "")
        XCTAssertEqual(model.confirmPassphrase, "")
    }

    func testRestoreDistinguishesWrongSecretStructuralAndFencingErrorsAndChecksRecoveryChecksumFirst() async throws {
        let formatted = try validFormattedRecoveryKey()
        let service = StubKeyBackupService()
        let remote = KeyBackupRemoteSummary(
            revision: 2,
            kdfKind: .recoveryKey,
            publishedAt: "2026-12-17T17:25:00Z"
        )
        let model = KeyBackupModel(
            service: service,
            hasLocalVault: false,
            remoteBackup: remote,
            featureGate: enabledGate
        )
        model.activeTab = .restore
        model.mode = .recoveryKey

        // Invalid checksum MUST fail before reaching service and wipe input.
        let badChecksum = String(formatted.dropLast()) + (formatted.last == "0" ? "1" : "0")
        model.restoreRecoveryKey = badChecksum
        await model.restoreFromServer()
        XCTAssertEqual(model.errorBannerKey, "backup.error.invalid_recovery_key")
        XCTAssertEqual(model.restoreRecoveryKey, "")
        XCTAssertTrue(service.restoreServerCalls.isEmpty)

        // Wrong secret -> backup.error.wrong_secret (distinct from structural/fencing).
        service.restoreServerResult = .failure(.authenticationFailed)
        model.restoreRecoveryKey = formatted
        await model.restoreFromServer()
        XCTAssertEqual(model.errorBannerKey, "backup.error.wrong_secret")
        XCTAssertEqual(model.restoreRecoveryKey, "")
        XCTAssertEqual(service.restoreServerCalls.count, 1)

        // Structural error -> backup.error.invalid_backup.
        service.restoreServerResult = .failure(.organisationMismatch)
        model.restoreRecoveryKey = formatted
        await model.restoreFromServer()
        XCTAssertEqual(model.errorBannerKey, "backup.error.invalid_backup")

        // Fencing failure -> backup.error.fence_required.
        service.restoreServerResult = .failure(.restoreRequired)
        model.restoreRecoveryKey = formatted
        await model.restoreFromServer()
        XCTAssertEqual(model.errorBannerKey, "backup.error.fence_required")
    }

    func testFencedRestoreRefusedWhenLocalVaultAlreadyExists() async throws {
        let formatted = try validFormattedRecoveryKey()
        let service = StubKeyBackupService()
        let remote = KeyBackupRemoteSummary(
            revision: 3,
            kdfKind: .recoveryKey,
            publishedAt: "2026-12-17T17:30:00Z"
        )
        let model = KeyBackupModel(
            service: service,
            hasLocalVault: true,
            remoteBackup: remote,
            featureGate: enabledGate
        )
        model.activeTab = .restore
        model.mode = .recoveryKey
        model.restoreRecoveryKey = formatted

        XCTAssertFalse(model.canSubmitRestoreFromServer)
        await model.restoreFromServer()
        XCTAssertEqual(model.errorBannerKey, "backup.error.vault_exists")
        XCTAssertEqual(model.restoreRecoveryKey, "")
        XCTAssertTrue(service.restoreServerCalls.isEmpty)
    }

    func testDeleteServerBackupRequiresExplicitConfirmationAndClearsRemoteSummary() async {
        let service = StubKeyBackupService()
        let remote = KeyBackupRemoteSummary(
            revision: 4,
            kdfKind: .passphrase,
            publishedAt: "2026-12-17T17:35:00Z"
        )
        let model = KeyBackupModel(
            service: service,
            hasLocalVault: true,
            remoteBackup: remote,
            featureGate: enabledGate
        )
        model.showsDeleteConfirmation = true
        await model.confirmDeleteServerBackup()
        XCTAssertEqual(service.deleteCalls, 1)
        XCTAssertFalse(model.showsDeleteConfirmation)
        XCTAssertNil(model.remoteBackup)
        XCTAssertEqual(model.statusBannerKey, "backup.delete.success")
    }

    func testReleaseGateKeepsYouScreenEntryHiddenAndModelDisabled() async {
        XCTAssertFalse(YouScreen.isKeyBackupEntryEnabled(featureGate: .disabled))
        XCTAssertTrue(YouScreen.isKeyBackupEntryEnabled(featureGate: enabledGate))

        let service = StubKeyBackupService()
        let disabledModel = KeyBackupModel(
            service: service,
            hasLocalVault: true,
            featureGate: .disabled
        )
        XCTAssertFalse(disabledModel.isAvailable)
        XCTAssertFalse(disabledModel.canCreateBackup)
        XCTAssertFalse(disabledModel.canPublishPending)
        XCTAssertFalse(disabledModel.canSubmitRestoreFromServer)
        await disabledModel.loadStatus()
        XCTAssertEqual(disabledModel.errorBannerKey, "backup.error.unavailable")
    }

    func testBackupLocalizedCopyResolvesInEnglishAndFrench() throws {
        let english = try XCTUnwrap(Bundle.main.path(forResource: "en", ofType: "lproj").flatMap(Bundle.init(path:)))
        let french = try XCTUnwrap(Bundle.main.path(forResource: "fr", ofType: "lproj").flatMap(Bundle.init(path:)))

        let keys = [
            "backup.entry.title",
            "backup.restore.transfer_warning",
            "backup.error.wrong_secret",
            "backup.error.vault_exists",
            "backup.error.fence_required",
            "backup.error.invalid_backup",
            "backup.recovery.confirm_saved",
        ]
        for key in keys {
            let en = english.localizedString(forKey: key, value: "__MISSING__", table: nil)
            let fr = french.localizedString(forKey: key, value: "__MISSING__", table: nil)
            XCTAssertNotEqual(en, "__MISSING__", "Missing EN copy for \(key)")
            XCTAssertNotEqual(fr, "__MISSING__", "Missing FR copy for \(key)")
            XCTAssertNotEqual(en, key)
            XCTAssertNotEqual(fr, key)
        }
    }

    func testLateSealCompletionAfterClearSensitiveStateNeverRepopulatesDisplayedRecoveryKey() async throws {
        let formatted = try validFormattedRecoveryKey()
        let lateKey = "01950000-0000-7000-8000-000000000801"
        let gate = AsyncBarrierService(
            sealResult: .success(KeyBackupSealedResult(
                capsuleData: Data(repeating: 0xab, count: 64),
                revision: 1,
                formattedRecoveryKey: formatted,
                idempotencyKey: lateKey
            ))
        )
        let model = KeyBackupModel(service: gate, hasLocalVault: true, featureGate: enabledGate)

        let sealTask = Task { await model.createBackup() }
        await gate.waitUntilSealEntered()

        // User dismisses / signs out while seal is still in flight.
        model.handleDismiss()
        XCTAssertNil(model.displayedRecoveryKey)
        XCTAssertFalse(model.isBusy)

        // Late seal completes after dismissal; lifecycleGeneration fence must drop the result
        // AND discard only that late capsule's exact idempotencyKey!
        await gate.resumeSeal()
        await sealTask.value

        XCTAssertNil(model.displayedRecoveryKey, "Late seal MUST NOT repopulate displayedRecoveryKey after dismiss")
        XCTAssertFalse(model.hasPendingSealedBackup)
        XCTAssertNil(model.pendingExportData)
        let discardedKeys = await gate.discardedKeys()
        XCTAssertTrue(discardedKeys.contains(lateKey))
    }

    func testPublishClearsDisplayedRecoveryKeyImmediatelyBeforeNetworkCompletesAndOnError() async throws {
        let formatted = try validFormattedRecoveryKey()
        let gate = AsyncBarrierService(
            sealResult: .success(KeyBackupSealedResult(
                capsuleData: Data(repeating: 0xcd, count: 64),
                revision: 1,
                formattedRecoveryKey: formatted
            )),
            publishResult: .failure(.network)
        )
        let model = KeyBackupModel(service: gate, hasLocalVault: true, featureGate: enabledGate)

        // Seal first (completes immediately when we resume).
        let sealTask = Task { await model.createBackup() }
        await gate.waitUntilSealEntered()
        await gate.resumeSeal()
        await sealTask.value

        XCTAssertEqual(model.displayedRecoveryKey, formatted)
        model.hasConfirmedRecoveryKeySaved = true

        // Start publish: displayedRecoveryKey MUST be cleared immediately before publish awaits return!
        let publishTask = Task { await model.publishPendingBackup() }
        await gate.waitUntilPublishEntered()
        XCTAssertNil(model.displayedRecoveryKey, "displayedRecoveryKey must clear immediately as soon as publish starts")

        // Transient network failure must NOT re-expose the recovery key.
        await gate.resumePublish()
        await publishTask.value
        XCTAssertNil(model.displayedRecoveryKey)
        XCTAssertEqual(model.errorBannerKey, "backup.error.network")
    }

    func testCoordinatorKeyBackupServiceForwardsResealSecretOn409AndSessionFactorySeam() async throws {
        let orgId = "01950000-0000-7000-8000-0000000000a1"
        let accountId = "01950000-0000-7000-8000-0000000000b1"
        let membershipId = "01950000-0000-7000-8000-0000000000c1"
        let deviceId = "01950000-0000-7000-8000-0000000000d1"
        let vaultId = "01950000-0000-7000-8000-0000000000e1"

        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-app-g10-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)

        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: vaultId,
            baseDirectory: dir,
            authority: authority
        )
        _ = try await store.compareAndSwapDeviceAsync(ConfidentialDeviceCasRequest(
            expectedHostGen: 0,
            newHostGen: 1,
            expectedDeviceNativeGen: 0,
            newNativeGen: 1,
            kmve1: Data("KMVE1-existing".utf8),
            checkpoint: Data("KDV1-existing".utf8),
            httpRecord: Data("{\"ok\":1}".utf8)
        ))

        let scope = ConfidentialBackupScope(
            organisationId: orgId,
            accountId: accountId,
            membershipId: membershipId,
            deviceId: deviceId
        )
        let relay = AppConflictRelay(deviceId: deviceId)
        let engine = AppKvkb1Engine(scope: scope)
        let fence = AppNoopFence(scope: scope)
        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: engine,
            fence: fence,
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        let adapter = CoordinatorKeyBackupService(coordinator: coordinator)
        let model = KeyBackupModel(service: adapter, hasLocalVault: true, featureGate: enabledGate)

        // End-to-end recovery-key seal + publish hitting 409 X-Kodera-Next-Backup-Epoch: 5.
        await model.createBackup()
        XCTAssertNotNil(model.displayedRecoveryKey)
        model.hasConfirmedRecoveryKeySaved = true
        await model.publishPendingBackup()
        XCTAssertEqual(model.remoteBackup?.revision, 5)
        XCTAssertEqual(model.statusBannerKey, "backup.publish.success")
        XCTAssertNil(model.displayedRecoveryKey)

        // Verify AppSessionModel DEBUG seam defaults fail-closed and honors injected factory.
        let suite = "io.kodera.keybackup.seam.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let configuration = AppConfiguration.read({ _ in "" }, loopback: .refuse, admitsDevelopmentIssuer: false)
        let session = AppSessionModel(
            configuration: configuration,
            service: nil,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, service in
                try CoreRequester(coreApiOrigin: origin, loopback: policy, tokens: service)
            }
        )
        let defaultStatus = await session.makeKeyBackupService().fetchStatus()
        XCTAssertEqual(defaultStatus, .failure(.relayDisabled))

        session.keyBackupServiceFactory = { adapter }
        let injectedService = session.makeKeyBackupService()
        XCTAssertTrue(injectedService is CoordinatorKeyBackupService)
    }

    func testRetryable503PreservesResealSecretSoManualRetryHitting409AutoReseals() async throws {
        let orgId = "01950000-0000-7000-8000-0000000000a1"
        let accountId = "01950000-0000-7000-8000-0000000000b1"
        let membershipId = "01950000-0000-7000-8000-0000000000c1"
        let deviceId = "01950000-0000-7000-8000-0000000000d1"
        let vaultId = "01950000-0000-7000-8000-0000000000e1"

        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-app-g10-503-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)

        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: vaultId,
            baseDirectory: dir,
            authority: authority
        )
        _ = try await store.compareAndSwapDeviceAsync(ConfidentialDeviceCasRequest(
            expectedHostGen: 0,
            newHostGen: 1,
            expectedDeviceNativeGen: 0,
            newNativeGen: 1,
            kmve1: Data("KMVE1-existing".utf8),
            checkpoint: Data("KDV1-existing".utf8),
            httpRecord: Data("{\"ok\":1}".utf8)
        ))

        let scope = ConfidentialBackupScope(
            organisationId: orgId,
            accountId: accountId,
            membershipId: membershipId,
            deviceId: deviceId
        )
        // Attempt 1 -> 503 (retryable); Attempt 2 -> 409 (nextBackupEpoch = 6); Attempt 3 -> 201!
        let relay = AppConflictRelay(deviceId: deviceId, firstErrorIs503: true, nextEpoch: 6)
        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: AppKvkb1Engine(scope: scope),
            fence: AppNoopFence(scope: scope),
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        let adapter = CoordinatorKeyBackupService(coordinator: coordinator)
        let model = KeyBackupModel(service: adapter, hasLocalVault: true, featureGate: enabledGate)

        await model.createBackup()
        model.hasConfirmedRecoveryKeySaved = true

        // First publish fails with transient 503: pending backup and reseal secret MUST stay intact.
        await model.publishPendingBackup()
        XCTAssertEqual(model.errorBannerKey, "backup.error.network")
        XCTAssertTrue(model.hasPendingSealedBackup)

        // Manual retry hits 409 (nextBackupEpoch = 6) -> automatically reseals and succeeds!
        await model.publishPendingBackup()
        XCTAssertEqual(model.remoteBackup?.revision, 6)
        XCTAssertEqual(model.statusBannerKey, "backup.publish.success")
        XCTAssertFalse(model.hasPendingSealedBackup)
    }

    func testPendingStateClearsOnDeleteTerminalOverflowAndSheetDismissSyncsCoordinator() async throws {
        let orgId = "01950000-0000-7000-8000-0000000000a1"
        let accountId = "01950000-0000-7000-8000-0000000000b1"
        let membershipId = "01950000-0000-7000-8000-0000000000c1"
        let deviceId = "01950000-0000-7000-8000-0000000000d1"
        let vaultId = "01950000-0000-7000-8000-0000000000e1"

        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-app-g10-sync-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)

        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: vaultId,
            baseDirectory: dir,
            authority: authority
        )
        _ = try await store.compareAndSwapDeviceAsync(ConfidentialDeviceCasRequest(
            expectedHostGen: 0,
            newHostGen: 1,
            expectedDeviceNativeGen: 0,
            newNativeGen: 1,
            kmve1: Data("KMVE1-existing".utf8),
            checkpoint: Data("KDV1-existing".utf8),
            httpRecord: Data("{\"ok\":1}".utf8)
        ))

        let scope = ConfidentialBackupScope(
            organisationId: orgId,
            accountId: accountId,
            membershipId: membershipId,
            deviceId: deviceId
        )
        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: AppConflictRelay(deviceId: deviceId),
            engine: AppKvkb1Engine(scope: scope),
            fence: AppNoopFence(scope: scope),
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        let adapter = CoordinatorKeyBackupService(coordinator: coordinator)
        let model = KeyBackupModel(service: adapter, hasLocalVault: true, featureGate: enabledGate)

        // 1. Dismissing the sheet clears BOTH UI state AND coordinator's pendingPublish!
        await model.createBackup()
        let pendingBeforeDismiss = await coordinator.pendingIdempotencyKey
        XCTAssertNotNil(pendingBeforeDismiss)
        model.handleDismiss()
        await model.waitForPendingDiscard()
        let pendingAfterDismiss = await coordinator.pendingIdempotencyKey
        XCTAssertNil(pendingAfterDismiss, "Dismissing sheet must leave no orphaned pending capsule in coordinator")

        // 2. Deleting server backup clears any staged pending backup & export data in UI.
        let stub = StubKeyBackupService()
        stub.sealRecoveryResult = .success(KeyBackupSealedResult(
            capsuleData: Data(repeating: 0x11, count: 64),
            revision: 2,
            formattedRecoveryKey: try validFormattedRecoveryKey()
        ))
        let deleteModel = KeyBackupModel(
            service: stub,
            hasLocalVault: true,
            remoteBackup: KeyBackupRemoteSummary(revision: 1, kdfKind: .recoveryKey, publishedAt: "2026-12-17T17:00:00Z"),
            featureGate: enabledGate
        )
        await deleteModel.createBackup()
        XCTAssertTrue(deleteModel.hasPendingSealedBackup)
        XCTAssertNotNil(deleteModel.pendingExportData)
        await deleteModel.confirmDeleteServerBackup()
        XCTAssertFalse(deleteModel.hasPendingSealedBackup)
        XCTAssertNil(deleteModel.pendingExportData)
        XCTAssertNil(deleteModel.displayedRecoveryKey)

        // 3. Terminal publish overflow (.invalidEpoch) clears UI pending backup & export data.
        stub.publishResult = .failure(.invalidEpoch)
        await deleteModel.createBackup()
        deleteModel.hasConfirmedRecoveryKeySaved = true
        await deleteModel.publishPendingBackup()
        XCTAssertFalse(deleteModel.hasPendingSealedBackup)
        XCTAssertNil(deleteModel.pendingExportData)
        XCTAssertEqual(deleteModel.errorBannerKey, "backup.error.invalid_backup")
    }

    func testPassphraseConfirmationUsesStrictUtf8ByteEqualityRejectingNfcVsNfd() {
        let model = KeyBackupModel(
            service: StubKeyBackupService(),
            hasLocalVault: true,
            featureGate: enabledGate
        )
        model.mode = .passphrase

        let nfc = "caf\u{00E9}-passphrase-12"
        let nfd = "cafe\u{0301}-passphrase-12"
        XCTAssertEqual(nfc, nfd, "Swift String equality treats NFC and NFD as equal")
        XCTAssertNotEqual(Data(nfc.utf8), Data(nfd.utf8), "UTF-8 bytes differ for PBKDF2")

        model.passphrase = nfc
        model.confirmPassphrase = nfd
        XCTAssertTrue(model.passphrasesMismatch)
        XCTAssertFalse(model.isPassphraseValidForCreate)
        XCTAssertFalse(model.canCreateBackup)

        model.confirmPassphrase = nfc
        XCTAssertFalse(model.passphrasesMismatch)
        XCTAssertTrue(model.isPassphraseValidForCreate)
        XCTAssertTrue(model.canCreateBackup)
    }

    func testScenePhaseRedactionKdfKindMismatchCopyAndNewLocalizations() throws {
        XCTAssertTrue(KeyBackupSheet.shouldShowRecoveryKey(scenePhase: .active))
        XCTAssertFalse(KeyBackupSheet.shouldShowRecoveryKey(scenePhase: .inactive))
        XCTAssertFalse(KeyBackupSheet.shouldShowRecoveryKey(scenePhase: .background))

        XCTAssertEqual(
            KeyBackupModel.errorKey(for: .kdfKindMismatch(expected: .recoveryKey, supplied: .passphrase)),
            "backup.error.wrong_mode_recovery_key"
        )
        XCTAssertEqual(
            KeyBackupModel.errorKey(for: .kdfKindMismatch(expected: .passphrase, supplied: .recoveryKey)),
            "backup.error.wrong_mode_passphrase"
        )

        let english = try XCTUnwrap(Bundle.main.path(forResource: "en", ofType: "lproj").flatMap(Bundle.init(path:)))
        let french = try XCTUnwrap(Bundle.main.path(forResource: "fr", ofType: "lproj").flatMap(Bundle.init(path:)))
        for key in [
            "backup.export.action",
            "backup.import.action",
            "backup.error.wrong_mode_recovery_key",
            "backup.error.wrong_mode_passphrase",
            "backup.recovery.hidden_background",
        ] {
            let en = english.localizedString(forKey: key, value: "__MISSING__", table: nil)
            let fr = french.localizedString(forKey: key, value: "__MISSING__", table: nil)
            XCTAssertNotEqual(en, "__MISSING__", "Missing EN copy for \(key)")
            XCTAssertNotEqual(fr, "__MISSING__", "Missing FR copy for \(key)")
            XCTAssertNotEqual(en, key)
            XCTAssertNotEqual(fr, key)
        }
    }

    func testKeyBackupSealedResultIsRedactedInDescriptionAndMirror() throws {
        let formatted = try validFormattedRecoveryKey()
        let sealed = KeyBackupSealedResult(
            capsuleData: Data(repeating: 0xaa, count: 64),
            revision: 3,
            formattedRecoveryKey: formatted,
            idempotencyKey: "01950000-0000-7000-8000-000000000802"
        )
        XCTAssertEqual(sealed.description, "[redacted]")
        XCTAssertEqual(sealed.debugDescription, "[redacted]")
        XCTAssertFalse(String(describing: sealed).contains(formatted))
        XCTAssertTrue(Mirror(reflecting: sealed).children.isEmpty)
    }

    func testConflict409RotationFollowedBy503RebindsResealSecretAndRefreshesPendingExportData() async throws {
        let orgId = "01950000-0000-7000-8000-0000000000a1"
        let accountId = "01950000-0000-7000-8000-0000000000b1"
        let membershipId = "01950000-0000-7000-8000-0000000000c1"
        let deviceId = "01950000-0000-7000-8000-0000000000d1"
        let vaultId = "01950000-0000-7000-8000-0000000000e1"

        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-app-g10-409-503-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)

        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: vaultId,
            baseDirectory: dir,
            authority: authority
        )
        _ = try await store.compareAndSwapDeviceAsync(ConfidentialDeviceCasRequest(
            expectedHostGen: 0,
            newHostGen: 1,
            expectedDeviceNativeGen: 0,
            newNativeGen: 1,
            kmve1: Data("KMVE1-existing".utf8),
            checkpoint: Data("KDV1-existing".utf8),
            httpRecord: Data("{\"ok\":1}".utf8)
        ))

        let scope = ConfidentialBackupScope(
            organisationId: orgId,
            accountId: accountId,
            membershipId: membershipId,
            deviceId: deviceId
        )
        // Sequence:
        // 1) 409 nextEpoch=5 -> coordinator auto-reseals to epoch 5 & rotates idempotencyKey
        // 2) immediate retry hits 503 (retryable) -> service rebinds PendingResealSecretBox & UI updates pendingExportData!
        // 3) manual retry hits 409 nextEpoch=8 -> rebound PendingResealSecretBox auto-reseals to epoch 8!
        // 4) immediate retry returns 201 at epoch 8!
        let relay = ScriptedPublishRelay(deviceId: deviceId, script: [.conflict(5), .unavailable503, .conflict(8), .accept])
        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: AppKvkb1Engine(scope: scope),
            fence: AppNoopFence(scope: scope),
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        let adapter = CoordinatorKeyBackupService(coordinator: coordinator)
        let model = KeyBackupModel(service: adapter, hasLocalVault: true, featureGate: enabledGate)

        await model.createBackup()
        let initialExportData = try XCTUnwrap(model.pendingExportData)
        let initialHeader = try Kvkb1.parseKvkb1Capsule(initialExportData)
        XCTAssertEqual(initialHeader.context.backupEpoch, 1)

        model.hasConfirmedRecoveryKeySaved = true

        // First publish: 409(5) -> auto-reseal to epoch 5 -> immediate retry hits 503!
        let initialSnapshot = await coordinator.currentPendingSnapshot()
        let initialKey = try XCTUnwrap(initialSnapshot?.idempotencyKey)
        XCTAssertNil(initialSnapshot?.rotatedFromIdempotencyKey)

        await model.publishPendingBackup()
        XCTAssertEqual(model.errorBannerKey, "backup.error.network")
        XCTAssertTrue(model.hasPendingSealedBackup)

        // Rotated snapshot MUST record rotatedFromIdempotencyKey == initialKey!
        let rotatedSnapshot = await coordinator.currentPendingSnapshot()
        XCTAssertEqual(rotatedSnapshot?.rotatedFromIdempotencyKey, initialKey)
        XCTAssertNotEqual(rotatedSnapshot?.idempotencyKey, initialKey)

        // pendingExportData MUST now reflect the rotated epoch-5 capsule bytes!
        let rotatedExportData = try XCTUnwrap(model.pendingExportData)
        XCTAssertNotEqual(rotatedExportData, initialExportData)
        let rotatedHeader = try Kvkb1.parseKvkb1Capsule(rotatedExportData)
        XCTAssertEqual(rotatedHeader.context.backupEpoch, 5)

        // Manual retry: hits 409(8) -> rebound PendingResealSecretBox auto-reseals to epoch 8 -> succeeds!
        await model.publishPendingBackup()
        XCTAssertEqual(model.remoteBackup?.revision, 8)
        XCTAssertEqual(model.statusBannerKey, "backup.publish.success")
        XCTAssertFalse(model.hasPendingSealedBackup)
        XCTAssertNil(model.pendingExportData)
    }

    func testUnrelatedConcurrentSealIsNeverReboundWithPriorPublishResealSecret() async throws {
        let orgId = "01950000-0000-7000-8000-0000000000a2"
        let accountId = "01950000-0000-7000-8000-0000000000b2"
        let membershipId = "01950000-0000-7000-8000-0000000000c2"
        let deviceId = "01950000-0000-7000-8000-0000000000d2"
        let vaultId = "01950000-0000-7000-8000-0000000000e2"

        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-app-g10-concurrent-rebind-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)

        let authority = ConfidentialAuthorityToken()
        let store = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: vaultId,
            baseDirectory: dir,
            authority: authority
        )
        _ = try await store.compareAndSwapDeviceAsync(ConfidentialDeviceCasRequest(
            expectedHostGen: 0,
            newHostGen: 1,
            expectedDeviceNativeGen: 0,
            newNativeGen: 1,
            kmve1: Data("KMVE1-existing".utf8),
            checkpoint: Data("KDV1-existing".utf8),
            httpRecord: Data("{\"ok\":1}".utf8)
        ))

        let scope = ConfidentialBackupScope(
            organisationId: orgId,
            accountId: accountId,
            membershipId: membershipId,
            deviceId: deviceId
        )
        let relay = Suspended503ThenConflictRelay(conflictNextEpoch: 9)
        let coordinator = ConfidentialKeyBackupCoordinator(
            scope: scope,
            store: store,
            authority: authority,
            relay: relay,
            engine: AppKvkb1Engine(scope: scope),
            fence: AppNoopFence(scope: scope),
            featureGate: enabledGate,
            staleOwnerTombstonePresent: { false }
        )
        let adapter = CoordinatorKeyBackupService(coordinator: coordinator)

        // Seal A through adapter (stores A's recovery-key reseal secret under keyA).
        let sealAResult = await adapter.sealRecoveryKey()
        guard case let .success(sealedA) = sealAResult else {
            return XCTFail("Expected seal A to succeed")
        }

        // Start publish A (suspends in relay).
        let publishATask = Task { await adapter.publishPending() }
        await relay.waitUntilFirstPublishEntered()

        // While publish A is in flight, an unrelated seal B replaces coordinator.pendingPublish
        // directly (rotatedFromIdempotencyKey == nil).
        let preparedB = try await coordinator.sealWithRecoveryKey()
        XCTAssertNotEqual(preparedB.idempotencyKey, sealedA.idempotencyKey)
        let snapshotB = await coordinator.currentPendingSnapshot()
        XCTAssertEqual(snapshotB?.idempotencyKey, preparedB.idempotencyKey)
        XCTAssertNil(snapshotB?.rotatedFromIdempotencyKey)

        // Resume publish A with retryable 503: MUST NOT rebind A's reseal secret onto B!
        await relay.resumeFirstPublishWith503()
        let publishAResult = await publishATask.value
        guard case .failure(.serviceUnavailable) = publishAResult else {
            return XCTFail("Expected 503 on publish A, got \(publishAResult)")
        }

        // Subsequent publish on B hits 409(9): because A's secret was cleared and NEVER rebound to B,
        // coordinator receives resealSecret == nil and fails closed with .conflict(nextBackupEpoch: 9)
        // instead of silently resealing B under A's recovery key!
        let publishBResult = await adapter.publishPending()
        guard case .failure(.conflict(nextBackupEpoch: 9)) = publishBResult else {
            return XCTFail("Expected .conflict(9) without auto-reseal from A's secret, got \(publishBResult)")
        }
        let callCount = await relay.publishCallCount()
        XCTAssertEqual(callCount, 2, "Must not perform an auto-reseal retry using A's secret")
    }
}

private actor Suspended503ThenConflictRelay: ConfidentialKeyBackupRelay {
    private let conflictNextEpoch: UInt64
    private var calls = 0
    private var enteredFirst = false
    private var enteredContinuation: CheckedContinuation<Void, Never>?
    private var resumeContinuation: CheckedContinuation<Void, Never>?

    init(conflictNextEpoch: UInt64) {
        self.conflictNextEpoch = conflictNextEpoch
    }

    func publishCallCount() -> Int { calls }

    func waitUntilFirstPublishEntered() async {
        if enteredFirst { return }
        await withCheckedContinuation { enteredContinuation = $0 }
    }

    func resumeFirstPublishWith503() {
        resumeContinuation?.resume()
        resumeContinuation = nil
    }

    func getKeyBackup(organisationId: String) async throws(ConfidentialRelayError) -> ConfidentialKeyBackup {
        throw .httpStatus(status: 404, retryAfterSeconds: nil, nextVerificationRevision: nil, nextBackupEpoch: nil)
    }

    func publishKeyBackup(
        organisationId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialKeyBackupMetadata {
        calls += 1
        if calls == 1 {
            enteredFirst = true
            enteredContinuation?.resume()
            enteredContinuation = nil
            await withCheckedContinuation { resumeContinuation = $0 }
            throw .httpStatus(status: 503, retryAfterSeconds: 2, nextVerificationRevision: nil, nextBackupEpoch: nil)
        }
        throw .problem(ConfidentialProblem(
            type: ConfidentialProblemType.conflict,
            status: 409,
            title: "Conflict",
            nextBackupEpoch: conflictNextEpoch
        ))
    }

    func deleteKeyBackup(organisationId: String) async throws(ConfidentialRelayError) -> ConfidentialDiscardedKeyBackup {
        ConfidentialDiscardedKeyBackup(nextBackupEpoch: nil)
    }
}

private final class ScriptedPublishRelay: ConfidentialKeyBackupRelay, @unchecked Sendable {
    enum Step {
        case conflict(UInt64)
        case unavailable503
        case accept
    }

    private let lock = NSLock()
    private let deviceId: String
    private var script: [Step]

    init(deviceId: String, script: [Step]) {
        self.deviceId = deviceId
        self.script = script
    }

    func getKeyBackup(organisationId: String) async throws(ConfidentialRelayError) -> ConfidentialKeyBackup {
        throw .httpStatus(status: 404, retryAfterSeconds: nil, nextVerificationRevision: nil, nextBackupEpoch: nil)
    }

    func publishKeyBackup(
        organisationId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialKeyBackupMetadata {
        let step: Step = lock.withLock {
            script.isEmpty ? .accept : script.removeFirst()
        }
        switch step {
        case let .conflict(nextEpoch):
            throw .problem(ConfidentialProblem(
                type: ConfidentialProblemType.conflict,
                status: 409,
                title: "Conflict",
                nextBackupEpoch: nextEpoch
            ))
        case .unavailable503:
            throw .httpStatus(status: 503, retryAfterSeconds: 2, nextVerificationRevision: nil, nextBackupEpoch: nil)
        case .accept:
            guard let json = try? JSONSerialization.jsonObject(with: signedBody) as? [String: Any],
                  let capB64 = json["capsule"] as? String,
                  let capBytes = Data(base64Encoded: capB64),
                  let epoch = (json["backupEpoch"] as? NSNumber)?.uint64Value else {
                throw .protocolViolation
            }
            return ConfidentialKeyBackupMetadata(
                backupEpoch: epoch,
                kdfKind: "recovery-key",
                iterations: 0,
                capsuleSha256: Kvkb1.capsuleSha256(capBytes),
                sourceDeviceId: deviceId,
                publishedAt: "2026-12-17T18:10:00Z"
            )
        }
    }

    func deleteKeyBackup(organisationId: String) async throws(ConfidentialRelayError) -> ConfidentialDiscardedKeyBackup {
        ConfidentialDiscardedKeyBackup(nextBackupEpoch: nil)
    }
}

private actor AsyncBarrierService: KeyBackupService {
    private let sealResult: Result<KeyBackupSealedResult, ConfidentialKeyBackupError>
    private let publishResult: Result<KeyBackupRemoteSummary, ConfidentialKeyBackupError>
    private var sealEnteredContinuation: CheckedContinuation<Void, Never>?
    private var sealResumeContinuation: CheckedContinuation<Void, Never>?
    private var sealEntered = false
    private var publishEnteredContinuation: CheckedContinuation<Void, Never>?
    private var publishResumeContinuation: CheckedContinuation<Void, Never>?
    private var publishEntered = false
    private nonisolated let clearCounter = ClearCounter()
    private var recordedDiscards: [String?] = []

    init(
        sealResult: Result<KeyBackupSealedResult, ConfidentialKeyBackupError>,
        publishResult: Result<KeyBackupRemoteSummary, ConfidentialKeyBackupError> = .failure(.relayDisabled)
    ) {
        self.sealResult = sealResult
        self.publishResult = publishResult
    }

    func waitUntilSealEntered() async {
        if sealEntered { return }
        await withCheckedContinuation { sealEnteredContinuation = $0 }
    }

    func resumeSeal() {
        sealEntered = false
        sealResumeContinuation?.resume()
        sealResumeContinuation = nil
    }

    func waitUntilPublishEntered() async {
        if publishEntered { return }
        await withCheckedContinuation { publishEnteredContinuation = $0 }
    }

    func resumePublish() {
        publishEntered = false
        publishResumeContinuation?.resume()
        publishResumeContinuation = nil
    }

    func clearCalls() -> Int { clearCounter.value }
    func discardedKeys() -> [String?] { recordedDiscards }

    nonisolated func clearPendingResealSecret() { clearCounter.increment() }

    func discardPendingBackup(matchingIdempotencyKey expectedKey: String?) async {
        recordedDiscards.append(expectedKey)
    }

    func fetchStatus() async -> Result<KeyBackupStatusSnapshot, ConfidentialKeyBackupError> {
        .success(KeyBackupStatusSnapshot(hasLocalVault: true, remoteBackup: nil))
    }

    func sealRecoveryKey() async -> Result<KeyBackupSealedResult, ConfidentialKeyBackupError> {
        sealEntered = true
        sealEnteredContinuation?.resume()
        sealEnteredContinuation = nil
        await withCheckedContinuation { sealResumeContinuation = $0 }
        return sealResult
    }

    func sealPassphrase(_ passphrase: String) async -> Result<KeyBackupSealedResult, ConfidentialKeyBackupError> {
        sealResult
    }

    func publishPending() async -> Result<KeyBackupRemoteSummary, ConfidentialKeyBackupError> {
        publishEntered = true
        publishEnteredContinuation?.resume()
        publishEnteredContinuation = nil
        await withCheckedContinuation { publishResumeContinuation = $0 }
        return publishResult
    }

    func deleteServerBackup() async -> Result<UInt64?, ConfidentialKeyBackupError> { .success(nil) }
    func restoreFromServer(secret: ConfidentialRestoreSecretInput) async -> Result<Void, ConfidentialKeyBackupError> { .success(()) }
    func restoreFromImportedData(_ data: Data, secret: ConfidentialRestoreSecretInput) async -> Result<Void, ConfidentialKeyBackupError> { .success(()) }
}

private final class ClearCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0
    var value: Int { lock.withLock { count } }
    func increment() { lock.withLock { count += 1 } }
}

private final class AppConflictRelay: ConfidentialKeyBackupRelay, @unchecked Sendable {
    private let lock = NSLock()
    private let deviceId: String
    private let firstErrorIs503: Bool
    private let nextEpoch: UInt64
    private var attempt = 0

    init(deviceId: String, firstErrorIs503: Bool = false, nextEpoch: UInt64 = 5) {
        self.deviceId = deviceId
        self.firstErrorIs503 = firstErrorIs503
        self.nextEpoch = nextEpoch
    }

    func getKeyBackup(organisationId: String) async throws(ConfidentialRelayError) -> ConfidentialKeyBackup {
        throw .httpStatus(status: 404, retryAfterSeconds: nil, nextVerificationRevision: nil, nextBackupEpoch: nil)
    }

    func publishKeyBackup(
        organisationId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialKeyBackupMetadata {
        let currentAttempt = lock.withLock {
            attempt += 1
            return attempt
        }
        if firstErrorIs503 && currentAttempt == 1 {
            throw .httpStatus(status: 503, retryAfterSeconds: 2, nextVerificationRevision: nil, nextBackupEpoch: nil)
        }
        let conflictAttempt = firstErrorIs503 ? 2 : 1
        if currentAttempt == conflictAttempt {
            throw .problem(ConfidentialProblem(
                type: ConfidentialProblemType.conflict,
                status: 409,
                title: "Conflict",
                nextBackupEpoch: nextEpoch
            ))
        }
        guard let json = try? JSONSerialization.jsonObject(with: signedBody) as? [String: Any],
              let capB64 = json["capsule"] as? String,
              let capBytes = Data(base64Encoded: capB64),
              let epoch = (json["backupEpoch"] as? NSNumber)?.uint64Value else {
            throw .protocolViolation
        }
        return ConfidentialKeyBackupMetadata(
            backupEpoch: epoch,
            kdfKind: "recovery-key",
            iterations: 0,
            capsuleSha256: Kvkb1.capsuleSha256(capBytes),
            sourceDeviceId: deviceId,
            publishedAt: "2026-12-17T17:40:00Z"
        )
    }

    func deleteKeyBackup(organisationId: String) async throws(ConfidentialRelayError) -> ConfidentialDiscardedKeyBackup {
        ConfidentialDiscardedKeyBackup(nextBackupEpoch: nil)
    }
}

private struct AppKvkb1Engine: ConfidentialKeyBackupEngine {
    let scope: ConfidentialBackupScope

    func inspectHeader(
        capsule: Data,
        expectedOrganisationId: String,
        expectedAccountId: String,
        expectedEpoch: UInt64?,
        source: ConfidentialBackupSource
    ) throws(ConfidentialKeyBackupError) -> ConfidentialKvkb1InspectedHeader {
        try Kvkb1HeaderInspector.inspect(
            capsule: capsule,
            expectedOrganisationId: expectedOrganisationId,
            expectedAccountId: expectedAccountId,
            expectedEpoch: expectedEpoch,
            source: source
        )
    }

    func sealMobileBackup(
        secret32: ConfidentialSecretBytes,
        kdf: ConfidentialKvkb1KdfSelection,
        backupEpoch: UInt64
    ) throws(ConfidentialKeyBackupError) -> ConfidentialSealedBackup {
        let materialBytes = secret32.withUnsafeBytes { Data($0) }
        let explicitSalt: Data?
        switch kdf {
        case .recoveryKey: explicitSalt = nil
        case let .passphrase(_, salt): explicitSalt = salt
        }
        let capsule: Data
        do {
            capsule = try Kvkb1.sealMobileKvkb1WithSecret(
                Data("{\"vault\":\"app-test\"}".utf8),
                context: Kvkb1Context(
                    organisationId: scope.organisationId,
                    accountId: scope.accountId,
                    backupEpoch: backupEpoch
                ),
                kdfKind: kdf.kind.rawValue,
                iterations: kdf.iterations,
                secret32: materialBytes,
                explicitSalt: explicitSalt
            )
        } catch {
            throw .from(error)
        }
        return ConfidentialSealedBackup(
            capsule: capsule,
            capsuleSha256: Kvkb1.capsuleSha256(capsule),
            backupEpoch: backupEpoch,
            kdfKind: kdf.kind,
            iterations: kdf.iterations
        )
    }

    func signPublishKeyBackup(
        capsule: Data,
        capsuleSha256Hex: String,
        backupEpoch: UInt64
    ) throws(ConfidentialKeyBackupError) -> Data {
        guard Kvkb1.capsuleSha256(capsule) == capsuleSha256Hex else { throw .invalidHeader }
        return Data("{\"backupEpoch\":\(backupEpoch),\"capsule\":\"\(capsule.base64EncodedString())\",\"deviceId\":\"\(scope.deviceId ?? "")\",\"signature\":\"AAAA\"}".utf8)
    }

    func openMobileBackup(
        capsule: Data,
        secret32: ConfidentialSecretBytes,
        expectedOrganisationId: String,
        expectedAccountId: String
    ) throws(ConfidentialKeyBackupError) -> ConfidentialRestoredIdentity {
        ConfidentialRestoredIdentity(
            organisationId: scope.organisationId,
            accountId: scope.accountId,
            deviceId: scope.deviceId ?? "",
            membershipId: scope.membershipId,
            kmve1Envelope: Data("KMVE1-restored".utf8),
            deviceCheckpoint: Data("KDV1-restored".utf8),
            deviceHttpRecord: Data("{\"restored\":1}".utf8),
            hostGeneration: 1,
            nativeGeneration: 1
        )
    }
}

private struct AppNoopFence: ConfidentialPriorIncarnationFence {
    let scope: ConfidentialBackupScope
    func establishPriorIncarnationFence(
        organisationId: String,
        accountId: String,
        deviceId: String,
        membershipId: String,
        backupEpoch: UInt64
    ) async throws(ConfidentialKeyBackupError) -> ConfidentialPriorIncarnationFenceReceipt {
        ConfidentialPriorIncarnationFenceReceipt(
            organisationId: organisationId,
            accountId: accountId,
            deviceId: deviceId,
            membershipId: membershipId,
            fenced: true
        )
    }
}
