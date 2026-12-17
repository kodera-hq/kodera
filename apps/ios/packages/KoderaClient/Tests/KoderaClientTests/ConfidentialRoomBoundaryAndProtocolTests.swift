import Foundation
import XCTest
@testable import KoderaClient

final class ConfidentialRoomBoundaryAndProtocolTests: XCTestCase {
    private let orgId = "11111111-1111-4111-8111-111111111111"
    private let channelId = "22222222-2222-4222-8222-222222222222"
    private let ownDeviceId = "33333333-3333-4333-8333-333333333333"
    private let peerDeviceId = "44444444-4444-4444-8444-444444444444"
    private let ownSigningKey = String(repeating: "A", count: 43) + "="
    private let peerSigningKey = String(repeating: "B", count: 43) + "="
    private let peerMasterKey = String(repeating: "C", count: 43) + "="

    func testBoundaryPermitsPlaintextOnlyForOrdinaryState() {
        let nonPlaintextStates: [ConfidentialBoundaryState] = [
            .unknown,
            .confidentialVerified,
            .confidentialUnverified,
            .confidentialUnavailable,
            .quarantined(.markerRemoved),
            .quarantined(.invalidMarker),
            .quarantined(.channelMismatch),
            .quarantined(.algorithmMismatch),
        ]

        XCTAssertTrue(ConfidentialBoundaryState.ordinary.permitsPlaintext)
        XCTAssertFalse(ConfidentialBoundaryState.ordinary.isConfidentialOrQuarantined)
        XCTAssertFalse(ConfidentialBoundaryState.unknown.isConfidentialOrQuarantined)

        for state in nonPlaintextStates {
            XCTAssertFalse(state.permitsPlaintext, "State \(state) must never permit plaintext")
        }
        XCTAssertTrue(ConfidentialBoundaryState.confidentialVerified.isConfidentialOrQuarantined)
        XCTAssertTrue(ConfidentialBoundaryState.confidentialUnverified.isConfidentialOrQuarantined)
        XCTAssertTrue(ConfidentialBoundaryState.confidentialUnavailable.isConfidentialOrQuarantined)
        XCTAssertTrue(ConfidentialBoundaryState.quarantined(.markerRemoved).isConfidentialOrQuarantined)
    }

    func testStickyBoundaryTrackerQuarantinesWhenMarkerIsRemovedAfterConfidentialOrEncrypted() {
        var tracker = ConfidentialBoundaryTracker()

        // Ordinary channel permits plaintext until marked protected.
        let initial = tracker.observeChannel(
            organisationId: orgId,
            channelId: channelId,
            isConfidential: false
        )
        XCTAssertEqual(initial, .ordinary)
        XCTAssertTrue(initial.permitsPlaintext)

        // Marking confidential records protection.
        let confidential = tracker.observeChannel(
            organisationId: orgId,
            channelId: channelId,
            isConfidential: true
        )
        XCTAssertEqual(confidential, .confidentialUnavailable)
        XCTAssertFalse(confidential.permitsPlaintext)
        XCTAssertTrue(tracker.isProtected(organisationId: orgId, channelId: channelId))

        // Removing the confidential marker MUST yield sticky quarantine, NEVER plaintext!
        let afterRemoval = tracker.observeChannel(
            organisationId: orgId,
            channelId: channelId,
            isConfidential: false
        )
        XCTAssertEqual(afterRemoval, .quarantined(.markerRemoved))
        XCTAssertFalse(afterRemoval.permitsPlaintext)

        // Even setting isConfidential back to true or nil keeps sticky quarantine for the session.
        let afterFlipBack = tracker.observeChannel(
            organisationId: orgId,
            channelId: channelId,
            isConfidential: true
        )
        XCTAssertEqual(afterFlipBack, .quarantined(.markerRemoved))

        let afterNil = tracker.observeChannel(
            organisationId: orgId,
            channelId: channelId,
            isConfidential: nil
        )
        XCTAssertEqual(afterNil, .quarantined(.markerRemoved))

        // Encrypted flag on an otherwise unknown channel also triggers sticky quarantine on removal.
        let encryptedChannel = "55555555-5555-4555-8555-555555555555"
        let observedEncrypted = tracker.observeChannel(
            organisationId: orgId,
            channelId: encryptedChannel,
            isConfidential: nil,
            encrypted: true
        )
        XCTAssertEqual(observedEncrypted, .quarantined(.markerRemoved))
        XCTAssertFalse(observedEncrypted.permitsPlaintext)

        // Clear resets state on sign-out.
        tracker.clear()
        XCTAssertFalse(tracker.isProtected(organisationId: orgId, channelId: channelId))
        XCTAssertEqual(
            tracker.observeChannel(organisationId: orgId, channelId: channelId, isConfidential: false),
            .ordinary
        )
    }

    func testUnsupportedAlgorithmsAndFeaturesRefuseCleanly() {
        XCTAssertNil(ConfidentialBoundaryTracker.unsupportedReason(forAlgorithm: nil))
        XCTAssertNil(
            ConfidentialBoundaryTracker.unsupportedReason(
                forAlgorithm: ConfidentialRelayAlgorithm.openMLS.rawValue
            )
        )
        XCTAssertEqual(
            ConfidentialBoundaryTracker.unsupportedReason(
                forAlgorithm: ConfidentialBoundaryTracker.legacyMegolmAlgorithm
            ),
            .legacyEncryption
        )
        XCTAssertEqual(
            ConfidentialBoundaryTracker.unsupportedReason(forAlgorithm: "m.unknown.v1"),
            .legacyEncryption
        )

        var tracker = ConfidentialBoundaryTracker()
        let mismatched = tracker.observeChannel(
            organisationId: orgId,
            channelId: channelId,
            isConfidential: true,
            algorithm: "m.unexpected.v9"
        )
        XCTAssertEqual(mismatched, .quarantined(.algorithmMismatch))
        XCTAssertFalse(mismatched.permitsPlaintext)
    }

    func testClassifySessionRequiresFullVerificationAndPinnedMasterKeys() {
        let ownEntry = ConfidentialRosterEntry(
            deviceId: ownDeviceId,
            publicKey: Data(repeating: 0x01, count: 32),
            signingKeyBase64: ownSigningKey
        )
        let peerEntry = ConfidentialRosterEntry(
            deviceId: peerDeviceId,
            publicKey: Data(repeating: 0x02, count: 32),
            signingKeyBase64: peerSigningKey
        )
        let ownRecord = ConfidentialDeviceVerificationRecord(
            deviceId: ownDeviceId,
            state: .signed,
            signingKeyBase64: ownSigningKey,
            masterKeyBase64: nil
        )
        let peerRecord = ConfidentialDeviceVerificationRecord(
            deviceId: peerDeviceId,
            state: .signed,
            signingKeyBase64: peerSigningKey,
            masterKeyBase64: peerMasterKey
        )

        // Verified only when ready, no rekey, roster matches records, own key matches, and peer master key is pinned.
        let verified = ConfidentialBoundaryTracker.classifySession(
            ConfidentialSessionVerificationEvidence(
                sessionReady: true,
                rekeyRequired: false,
                roster: [ownEntry, peerEntry],
                verifiedDevices: [ownRecord, peerRecord],
                trustedMasterKeys: [peerDeviceId: peerMasterKey],
                ownDeviceId: ownDeviceId,
                ownSigningKeyBase64: ownSigningKey
            )
        )
        XCTAssertEqual(verified, .confidentialVerified)

        // Unpinned peer -> unverified.
        let unpinned = ConfidentialBoundaryTracker.classifySession(
            ConfidentialSessionVerificationEvidence(
                sessionReady: true,
                rekeyRequired: false,
                roster: [ownEntry, peerEntry],
                verifiedDevices: [ownRecord, peerRecord],
                trustedMasterKeys: [:],
                ownDeviceId: ownDeviceId,
                ownSigningKeyBase64: ownSigningKey
            )
        )
        XCTAssertEqual(unpinned, .confidentialUnverified)

        // Rekey required -> unverified even if all keys are pinned.
        let rekeying = ConfidentialBoundaryTracker.classifySession(
            ConfidentialSessionVerificationEvidence(
                sessionReady: true,
                rekeyRequired: true,
                roster: [ownEntry, peerEntry],
                verifiedDevices: [ownRecord, peerRecord],
                trustedMasterKeys: [peerDeviceId: peerMasterKey],
                ownDeviceId: ownDeviceId,
                ownSigningKeyBase64: ownSigningKey
            )
        )
        XCTAssertEqual(rekeying, .confidentialUnverified)

        // Session not ready -> unavailable.
        let unavailable = ConfidentialBoundaryTracker.classifySession(
            ConfidentialSessionVerificationEvidence(
                sessionReady: false,
                rekeyRequired: false,
                roster: [ownEntry],
                verifiedDevices: [ownRecord],
                trustedMasterKeys: [:],
                ownDeviceId: ownDeviceId,
                ownSigningKeyBase64: ownSigningKey
            )
        )
        XCTAssertEqual(unavailable, .confidentialUnavailable)
    }

    func testPlaintextBoundsEnforceUTF16UTF8LoneSurrogatesAndAttachments() throws {
        XCTAssertEqual(ConfidentialMessageBounds.maxTextUTF16CodeUnits, 4_000)
        XCTAssertEqual(ConfidentialMessageBounds.maxTextUTF8Bytes, 65_472)
        XCTAssertEqual(ConfidentialMessageBounds.maxAttachmentsPerMessage, 4)
        XCTAssertEqual(ConfidentialMessageBounds.maxAttachmentPlaintextBytes, 26_214_384)
        XCTAssertEqual(ConfidentialMessageBounds.maxHistoryItems, 200)

        // Exact 4,000 UTF-16 code units succeeds; 4,001 fails.
        XCTAssertNoThrow(
            try ConfidentialMessageBounds.validatePlaintext(String(repeating: "a", count: 4_000))
        )
        XCTAssertThrowsError(
            try ConfidentialMessageBounds.validatePlaintext(String(repeating: "a", count: 4_001))
        ) { error in
            XCTAssertEqual(
                error as? ConfidentialMessageValidationError,
                .textTooLongUTF16(actual: 4_001, max: 4_000)
            )
        }

        // Empty message without attachments fails; empty text WITH 1 attachment succeeds.
        XCTAssertThrowsError(try ConfidentialMessageBounds.validatePlaintext("   \n\t ")) { error in
            XCTAssertEqual(error as? ConfidentialMessageValidationError, .emptyMessage)
        }
        XCTAssertNoThrow(try ConfidentialMessageBounds.validatePlaintext("", attachmentsCount: 1))

        // Max 4 attachments passes; 5 attachments fails.
        XCTAssertNoThrow(try ConfidentialMessageBounds.validatePlaintext("hi", attachmentsCount: 4))
        XCTAssertThrowsError(try ConfidentialMessageBounds.validatePlaintext("hi", attachmentsCount: 5)) { error in
            XCTAssertEqual(
                error as? ConfidentialMessageValidationError,
                .tooManyAttachments(actual: 5, max: 4)
            )
        }

        // Valid surrogate pair (😀 = 0xD83D 0xDE00) passes; lone high/low/reversed surrogates fail.
        XCTAssertNoThrow(try ConfidentialMessageBounds.validateUTF16Units([0x0041, 0xD83D, 0xDE00]))
        XCTAssertThrowsError(try ConfidentialMessageBounds.validateUTF16Units([0x0041, 0xD83D])) { error in
            XCTAssertEqual(error as? ConfidentialMessageValidationError, .containsLoneSurrogate)
        }
        XCTAssertThrowsError(try ConfidentialMessageBounds.validateUTF16Units([0xDE00])) { error in
            XCTAssertEqual(error as? ConfidentialMessageValidationError, .containsLoneSurrogate)
        }
        XCTAssertThrowsError(try ConfidentialMessageBounds.validateUTF16Units([0xDE00, 0xD83D])) { error in
            XCTAssertEqual(error as? ConfidentialMessageValidationError, .containsLoneSurrogate)
        }
    }

    func testSealedAttachmentBoundsDescriptorsAndFailClosedSealer() async throws {
        // Exact cap 26,214,384 bytes passes; +1 byte fails; empty fails.
        let exactLimit = Data(count: ConfidentialMessageBounds.maxAttachmentPlaintextBytes)
        XCTAssertNoThrow(
            try ConfidentialMessageBounds.validateAttachmentPlaintext(
                exactLimit,
                filename: "report.pdf",
                mimeType: "application/pdf"
            )
        )
        let overLimit = Data(count: ConfidentialMessageBounds.maxAttachmentPlaintextBytes + 1)
        XCTAssertThrowsError(
            try ConfidentialMessageBounds.validateAttachmentPlaintext(
                overLimit,
                filename: "report.pdf",
                mimeType: "application/pdf"
            )
        ) { error in
            XCTAssertEqual(
                error as? ConfidentialMessageValidationError,
                .attachmentTooLarge(
                    actual: ConfidentialMessageBounds.maxAttachmentPlaintextBytes + 1,
                    max: ConfidentialMessageBounds.maxAttachmentPlaintextBytes
                )
            )
        }
        XCTAssertThrowsError(
            try ConfidentialMessageBounds.validateAttachmentPlaintext(
                Data(),
                filename: "empty.txt",
                mimeType: "text/plain"
            )
        ) { error in
            XCTAssertEqual(error as? ConfidentialMessageValidationError, .attachmentEmpty)
        }

        // Storage descriptor MUST enforce application/octet-stream, lowercase 64-hex SHA-256,
        // and AES-256-GCM ciphertext bounds [17, 26_214_400] (plaintext + 16 B GCM tag).
        XCTAssertEqual(ConfidentialMessageBounds.attachmentGcmTagBytes, 16)
        XCTAssertEqual(ConfidentialMessageBounds.minAttachmentCiphertextBytes, 17)
        XCTAssertEqual(ConfidentialMessageBounds.maxAttachmentCiphertextBytes, 26_214_400)

        let validSha = String(repeating: "a", count: 64)
        let storage = try ConfidentialSealedAttachmentStorageDescriptor(
            version: 1,
            algorithm: "AES-256-GCM",
            ciphertextSha256: validSha,
            ciphertextBytes: 128
        )
        XCTAssertEqual(storage.contentType, "application/octet-stream")

        // Exact lower (17 B = 1 B plaintext + 16 B GCM tag) and upper (26_214_400 B = 25 MiB) bounds succeed.
        XCTAssertNoThrow(
            try ConfidentialSealedAttachmentStorageDescriptor(
                version: 1,
                algorithm: "AES-256-GCM",
                ciphertextSha256: validSha,
                ciphertextBytes: 17
            )
        )
        XCTAssertNoThrow(
            try ConfidentialSealedAttachmentStorageDescriptor(
                version: 1,
                algorithm: "AES-256-GCM",
                ciphertextSha256: validSha,
                ciphertextBytes: 26_214_400
            )
        )
        // Below 17 B (missing GCM tag or empty plaintext) or above 26_214_400 B MUST fail.
        XCTAssertThrowsError(
            try ConfidentialSealedAttachmentStorageDescriptor(
                version: 1,
                algorithm: "AES-256-GCM",
                ciphertextSha256: validSha,
                ciphertextBytes: 16
            )
        ) { error in
            XCTAssertEqual(error as? ConfidentialAttachmentSealingError, .invalidStorageDescriptor)
        }
        XCTAssertThrowsError(
            try ConfidentialSealedAttachmentStorageDescriptor(
                version: 1,
                algorithm: "AES-256-GCM",
                ciphertextSha256: validSha,
                ciphertextBytes: 26_214_401
            )
        ) { error in
            XCTAssertEqual(error as? ConfidentialAttachmentSealingError, .invalidStorageDescriptor)
        }
        XCTAssertThrowsError(
            try ConfidentialSealedAttachmentStorageDescriptor(
                version: 1,
                algorithm: "AES-256-GCM",
                ciphertextSha256: validSha,
                ciphertextBytes: 128,
                contentType: "image/png"
            )
        ) { error in
            XCTAssertEqual(error as? ConfidentialAttachmentSealingError, .invalidStorageDescriptor)
        }

        // Secret descriptor redacts key and IV from descriptions.
        let secret = try ConfidentialSealedAttachmentSecretDescriptor(
            attachmentId: "66666666-6666-4666-8666-666666666666",
            attachmentRef: "blob-ref-1",
            keyBase64: "SECRET_KEY_MATERIAL_SHOULD_NEVER_LEAK",
            ivBase64: "SECRET_IV_MATERIAL_SHOULD_NEVER_LEAK",
            originalFilename: "budget.pdf",
            originalMimeType: "application/pdf",
            plaintextBytes: 112
        )
        XCTAssertFalse(secret.description.contains("SECRET_KEY_MATERIAL"))
        XCTAssertFalse(secret.debugDescription.contains("SECRET_IV_MATERIAL"))

        // ConfidentialSealedAttachment enforces storage.ciphertextBytes == secret.plaintextBytes + 16.
        XCTAssertNoThrow(try ConfidentialSealedAttachment(storage: storage, secret: secret))
        let mismatchedStorage = try ConfidentialSealedAttachmentStorageDescriptor(
            version: 1,
            algorithm: "AES-256-GCM",
            ciphertextSha256: validSha,
            ciphertextBytes: 127
        )
        XCTAssertThrowsError(try ConfidentialSealedAttachment(storage: mismatchedStorage, secret: secret)) { error in
            XCTAssertEqual(error as? ConfidentialAttachmentSealingError, .invalidStorageDescriptor)
        }

        // Default sealer fails closed and NEVER falls back to plaintext upload.
        let staged = try ConfidentialStagedAttachment(
            filename: "note.txt",
            mimeType: "text/plain",
            plaintext: Data("confidential".utf8)
        )
        let sealer = FailClosedConfidentialAttachmentSealer()
        do {
            _ = try await sealer.sealAndUpload(
                organisationId: orgId,
                channelId: channelId,
                roomId: nil,
                attachment: staged
            )
            XCTFail("FailClosedConfidentialAttachmentSealer must refuse sealing")
        } catch let error {
            XCTAssertEqual(error, .sealingUnavailable)
        }
    }

    func testTimelineUndecryptableRedactsTextAndSnapshotCapsHistoryAt200() {
        let undecryptable = ConfidentialTimelineItem(
            id: "u1",
            sequence: 1,
            senderDeviceId: peerDeviceId,
            isOwn: false,
            state: .undecryptable,
            text: "RAW_CIPHERTEXT_MUST_BE_STRIPPED",
            attachments: [
                ConfidentialAttachmentSummary(
                    id: "a1",
                    filename: "secret.pdf",
                    mimeType: "application/pdf",
                    sizeBytes: 10
                )
            ]
        )
        XCTAssertNil(undecryptable.text)
        XCTAssertTrue(undecryptable.attachments.isEmpty)

        let manyItems = (1...250).map { idx in
            ConfidentialTimelineItem(
                id: "m-\(idx)",
                sequence: UInt64(idx),
                senderDeviceId: ownDeviceId,
                isOwn: true,
                state: .delivered,
                text: "Message \(idx)"
            )
        }
        let snapshot = ConfidentialConversationSnapshot(
            surfaceState: .ready(verification: .verified, rekeyRequired: false),
            epoch: 3,
            roomId: "77777777-7777-4777-8777-777777777777",
            ownDeviceId: ownDeviceId,
            items: manyItems
        )
        XCTAssertEqual(snapshot.items.count, 200)
        XCTAssertEqual(snapshot.items.first?.id, "m-51")
        XCTAssertEqual(snapshot.items.last?.id, "m-250")
    }

    func testSurfaceStateInvariantsForTerminalStopsRekeyAwaitingKeysAndFailures() {
        let terminalStates: [ConfidentialSurfaceState] = [
            .terminalStop(.reAdmissionRequired),
            .terminalStop(.catchUpRequired),
        ]
        for state in terminalStates {
            XCTAssertFalse(state.permitsPlaintext)
            XCTAssertFalse(state.showsRetryAction, "Terminal stop must NEVER offer Retry")
            XCTAssertFalse(state.isComposerVisible, "Terminal stop must hide composer")
            XCTAssertFalse(state.isComposerEnabled)
            XCTAssertTrue(state.preservesReadOnlyHistory, "Terminal stop must preserve read-only history")
        }

        let awaitingNew = ConfidentialSurfaceState.awaitingKeys(ownDeviceId: ownDeviceId, roomExists: false)
        XCTAssertTrue(awaitingNew.showsCreateRoomAction)
        XCTAssertFalse(awaitingNew.showsRetryAction)
        XCTAssertFalse(awaitingNew.isComposerVisible)

        let awaitingExisting = ConfidentialSurfaceState.awaitingKeys(ownDeviceId: ownDeviceId, roomExists: true)
        XCTAssertFalse(awaitingExisting.showsCreateRoomAction, "Must hide Create when roomExists == true")
        XCTAssertTrue(awaitingExisting.showsRetryAction)
        XCTAssertFalse(awaitingExisting.isComposerVisible)

        let readyVerified = ConfidentialSurfaceState.ready(verification: .verified, rekeyRequired: false)
        XCTAssertEqual(readyVerified.boundaryState, .confidentialVerified)
        XCTAssertTrue(readyVerified.isComposerVisible)
        XCTAssertTrue(readyVerified.isComposerEnabled)

        let readyRekey = ConfidentialSurfaceState.ready(verification: .verified, rekeyRequired: true)
        XCTAssertEqual(readyRekey.boundaryState, .confidentialUnverified)
        XCTAssertTrue(readyRekey.isComposerVisible)
        XCTAssertFalse(readyRekey.isComposerEnabled, "Composer must be disabled while rekeyRequired == true")

        let transient = ConfidentialSurfaceState.transientFailure(.network)
        XCTAssertTrue(transient.showsRetryAction)
        XCTAssertTrue(transient.preservesReadOnlyHistory)
        XCTAssertFalse(transient.permitsPlaintext)

        let unsupportedStates: [ConfidentialSurfaceState] = [
            .unsupportedFeature(.legacyEncryption),
            .unsupportedFeature(.confidentialCalls),
            .unsupportedFeature(.confidentialPages),
        ]
        for state in unsupportedStates {
            XCTAssertFalse(state.permitsPlaintext)
            XCTAssertFalse(state.showsRetryAction)
            XCTAssertFalse(state.isComposerVisible)
            XCTAssertFalse(state.isComposerEnabled)
        }
    }
}
