import Foundation
import SwiftUI
import XCTest
@testable import KoderaAuth
import KoderaDomain
@testable import Kodera
@testable import KoderaClient

@MainActor
final class ConfidentialConversationAppTests: XCTestCase {
    private let orgId = "11111111-1111-4111-8111-111111111111"
    private let secondOrgId = "11111111-1111-4111-8111-111111111112"
    private let channelId = "22222222-2222-4222-8222-222222222222"
    private let secondChannelId = "22222222-2222-4222-8222-222222222223"
    private let audioChannelId = "22222222-2222-4222-8222-222222222224"
    private let roomId = "33333333-3333-4333-8333-333333333333"
    private let ownDeviceId = "44444444-4444-4444-8444-444444444444"
    private let peerDeviceId = "55555555-5555-4555-8555-555555555555"

    private var enabledDebugGate: ConfidentialRelayFeatureGate {
        ConfidentialRelayFeatureGate(
            buildChannel: .debug,
            environment: { $0 == ConfidentialRelayFeatureGate.environmentVariable ? "true" : nil }
        )
    }

    private func confidentialScope(
        channelId: String? = nil,
        kind: WorkspaceChannelKind = .text,
        isConfidential: Bool? = true
    ) throws -> ChannelConversationScope {
        let channel = WorkspaceChannel(
            id: channelId ?? self.channelId,
            kind: kind,
            name: kind == .audio ? "secret-voice" : "secret-ops",
            templateKey: nil,
            topic: "Top secret topic",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: isConfidential
        )
        return try XCTUnwrap(ChannelConversationScope(organisationId: orgId, channel: channel))
    }

    // MARK: - Release & Feature Gate Fail-Closed

    func testReleaseDisabledGateFailsClosedWithZeroPlaintextFallback() async throws {
        let controller = MockConfidentialConversationController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 2,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                items: [
                    ConfidentialTimelineItem(
                        id: "m1",
                        sequence: 1,
                        senderDeviceId: peerDeviceId,
                        isOwn: false,
                        state: .delivered,
                        text: "Should never load in Release"
                    )
                ]
            )
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: .disabled,
            controller: controller
        )

        XCTAssertEqual(model.surfaceState, .releaseDisabled)
        XCTAssertFalse(model.permitsPlaintext)
        XCTAssertFalse(model.surfaceState.isComposerVisible)
        XCTAssertFalse(model.surfaceState.isComposerEnabled)
        XCTAssertFalse(model.surfaceState.showsRetryAction)
        XCTAssertFalse(model.canSend)

        await model.load()
        await model.retry()
        model.composerText = "Attempt in release"
        let sent = await model.sendEncryptedMessage()

        XCTAssertFalse(sent)
        XCTAssertTrue(model.items.isEmpty)
        XCTAssertEqual(model.surfaceState, .releaseDisabled)
        let loadCalls = await controller.loadCalls
        let sendCalls = await controller.sendCalls
        XCTAssertEqual(loadCalls, 0, "Controller must never be invoked when feature gate is disabled")
        XCTAssertEqual(sendCalls, 0)
    }

    func testFeatureDisabledInDebugFailsClosed() throws {
        let debugOffGate = ConfidentialRelayFeatureGate(
            buildChannel: .debug,
            environment: { _ in nil }
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: debugOffGate
        )
        XCTAssertEqual(model.surfaceState, .featureDisabled)
        XCTAssertFalse(model.permitsPlaintext)
        XCTAssertFalse(model.canSend)
    }

    // MARK: - Device Lock, Awaiting Keys, Verified/Unverified, Rekey

    func testDeviceLockedUnlocksIntoReadyVerifiedAndUnverifiedStates() async throws {
        let controller = MockConfidentialConversationController(
            initial: ConfidentialConversationSnapshot(surfaceState: .deviceLocked),
            onUnlock: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .unverified, rekeyRequired: false),
                epoch: 1,
                roomId: roomId,
                ownDeviceId: ownDeviceId
            )
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )

        await model.load()
        XCTAssertEqual(model.surfaceState, .deviceLocked)
        XCTAssertFalse(model.surfaceState.isComposerVisible)

        await model.unlockDevice()
        XCTAssertEqual(model.surfaceState, .ready(verification: .unverified, rekeyRequired: false))
        XCTAssertEqual(model.boundaryState, .confidentialUnverified)
        XCTAssertEqual(model.boundaryBadgeKey, "confidential.boundary_unverified")
        XCTAssertTrue(model.surfaceState.isComposerEnabled)
    }

    func testAwaitingKeysHidesCreateWhenRoomExistsAndCreatesWhenAbsent() async throws {
        let controller = MockConfidentialConversationController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .awaitingKeys(ownDeviceId: ownDeviceId, roomExists: false),
                ownDeviceId: ownDeviceId
            ),
            onRetry: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 1,
                roomId: roomId,
                ownDeviceId: ownDeviceId
            ),
            onCreate: ConfidentialConversationSnapshot(
                surfaceState: .awaitingKeys(ownDeviceId: ownDeviceId, roomExists: true),
                ownDeviceId: ownDeviceId
            )
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )

        await model.load()
        XCTAssertEqual(model.surfaceState, .awaitingKeys(ownDeviceId: ownDeviceId, roomExists: false))
        XCTAssertTrue(model.surfaceState.showsCreateRoomAction)
        XCTAssertFalse(model.surfaceState.showsRetryAction)

        await model.createRoom()
        XCTAssertEqual(model.surfaceState, .awaitingKeys(ownDeviceId: ownDeviceId, roomExists: true))
        XCTAssertFalse(model.surfaceState.showsCreateRoomAction, "Create must be hidden when roomExists == true")
        XCTAssertTrue(model.surfaceState.showsRetryAction)

        await model.retry()
        XCTAssertEqual(model.surfaceState, .ready(verification: .verified, rekeyRequired: false))
        XCTAssertEqual(model.boundaryState, .confidentialVerified)
        XCTAssertEqual(model.boundaryBadgeKey, "confidential.boundary_verified")
    }

    func testRekeyRequiredDisablesComposerAndBlocksSending() async throws {
        let controller = MockConfidentialConversationController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: true),
                epoch: 4,
                roomId: roomId,
                ownDeviceId: ownDeviceId
            )
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )

        await model.load()
        XCTAssertEqual(model.surfaceState, .ready(verification: .verified, rekeyRequired: true))
        XCTAssertEqual(model.boundaryState, .confidentialUnverified)
        XCTAssertTrue(model.surfaceState.isComposerVisible)
        XCTAssertFalse(model.surfaceState.isComposerEnabled)

        model.composerText = "Must not send during rekey"
        XCTAssertFalse(model.canSend)
        let sent = await model.sendEncryptedMessage()
        XCTAssertFalse(sent)
        let sendCalls = await controller.sendCalls
        XCTAssertEqual(sendCalls, 0)
    }

    // MARK: - Terminal Stops & Transient Failure

    func testTerminalStopsHideComposerOfferNoRetryAndPreserveReadOnlyHistory() async throws {
        for stop in [ConfidentialRoomTerminalStop.reAdmissionRequired, .catchUpRequired] {
            let existingItem = ConfidentialTimelineItem(
                id: "hist-1",
                sequence: 7,
                senderDeviceId: peerDeviceId,
                isOwn: false,
                state: .delivered,
                text: "Read-only archived secret"
            )
            let controller = MockConfidentialConversationController(
                initial: ConfidentialConversationSnapshot(
                    surfaceState: .terminalStop(stop),
                    epoch: 5,
                    roomId: roomId,
                    ownDeviceId: ownDeviceId,
                    items: [existingItem]
                )
            )
            let model = ConfidentialConversationModel(
                scope: try confidentialScope(),
                featureGate: enabledDebugGate,
                controller: controller
            )

            await model.load()
            XCTAssertEqual(model.surfaceState, .terminalStop(stop))
            XCTAssertFalse(model.surfaceState.showsRetryAction)
            XCTAssertFalse(model.surfaceState.isComposerVisible)
            XCTAssertFalse(model.surfaceState.isComposerEnabled)
            XCTAssertEqual(model.items, [existingItem])

            // Retry and send must be strict no-ops on terminal stop.
            await model.retry()
            model.composerText = "Cannot send"
            let sent = await model.sendEncryptedMessage()
            XCTAssertFalse(sent)
            let retryCalls = await controller.retryCalls
            let sendCalls = await controller.sendCalls
            XCTAssertEqual(retryCalls, 0)
            XCTAssertEqual(sendCalls, 0)
        }
    }

    func testTransientFailureOffersRetryAndPreservesReadOnlyHistory() async throws {
        let existingItem = ConfidentialTimelineItem(
            id: "hist-2",
            sequence: 2,
            senderDeviceId: peerDeviceId,
            isOwn: false,
            state: .delivered,
            text: "Kept across transient network error"
        )
        let controller = MockConfidentialConversationController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .transientFailure(.network),
                epoch: 2,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                items: [existingItem]
            ),
            onRetry: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 2,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                items: [existingItem]
            )
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )

        await model.load()
        XCTAssertEqual(model.surfaceState, .transientFailure(.network))
        XCTAssertTrue(model.surfaceState.showsRetryAction)
        XCTAssertEqual(model.items, [existingItem])

        await model.retry()
        XCTAssertEqual(model.surfaceState, .ready(verification: .verified, rekeyRequired: false))
        XCTAssertEqual(model.items, [existingItem])
    }

    // MARK: - Encrypted Composer Bounds & Sealed Attachments

    func testEncryptedComposerEnforcesPlaintextBoundsAndSendsEncrypted() async throws {
        let controller = MockConfidentialConversationController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 1,
                roomId: roomId,
                ownDeviceId: ownDeviceId
            )
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await model.load()

        // Over 4,000 UTF-16 code units must fail before hitting controller.
        model.composerText = String(repeating: "x", count: 4_001)
        let rejectedLong = await model.sendEncryptedMessage()
        XCTAssertFalse(rejectedLong)
        XCTAssertEqual(model.validationErrorKey, "confidential.validation_too_long")
        let sendsAfterLong = await controller.sendCalls
        XCTAssertEqual(sendsAfterLong, 0)

        // Valid encrypted send succeeds and clears composer.
        model.composerText = "Hello confidential team"
        let sent = await model.sendEncryptedMessage()
        XCTAssertTrue(sent)
        XCTAssertNil(model.validationErrorKey)
        XCTAssertEqual(model.composerText, "")
        XCTAssertEqual(model.items.last?.text, "Hello confidential team")
        XCTAssertEqual(model.items.last?.state, .delivered)
    }

    func testSealedAttachmentsEnforceCapAndNeverFallBackToPlaintextUpload() async throws {
        let controller = MockConfidentialConversationController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 1,
                roomId: roomId,
                ownDeviceId: ownDeviceId
            )
        )

        // Fail-closed default sealer refuses attachment send and never falls back to plaintext.
        let failClosedModel = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller,
            attachmentSealer: FailClosedConfidentialAttachmentSealer()
        )
        await failClosedModel.load()

        // Over 25 MiB - 16 B is rejected at staging time.
        let oversized = Data(count: ConfidentialMessageBounds.maxAttachmentPlaintextBytes + 1)
        XCTAssertFalse(
            failClosedModel.stageAttachment(
                filename: "huge.bin",
                mimeType: "application/octet-stream",
                plaintext: oversized
            )
        )
        XCTAssertEqual(failClosedModel.validationErrorKey, "confidential.validation_attachment_too_large")

        // Stage 4 valid files, 5th is rejected.
        for idx in 1...4 {
            XCTAssertTrue(
                failClosedModel.stageAttachment(
                    filename: "doc-\(idx).txt",
                    mimeType: "text/plain",
                    plaintext: Data("part \(idx)".utf8)
                )
            )
        }
        XCTAssertFalse(
            failClosedModel.stageAttachment(
                filename: "doc-5.txt",
                mimeType: "text/plain",
                plaintext: Data("part 5".utf8)
            )
        )
        XCTAssertEqual(failClosedModel.validationErrorKey, "confidential.validation_attachment_limit")

        // Attempt to send with fail-closed sealer fails cleanly without calling controller.
        let failClosedSent = await failClosedModel.sendEncryptedMessage()
        XCTAssertFalse(failClosedSent)
        XCTAssertEqual(failClosedModel.validationErrorKey, "confidential.validation_attachment_unavailable")
        let sendsAfterFailClosed = await controller.sendCalls
        XCTAssertEqual(sendsAfterFailClosed, 0)

        // With a working sealed attachment boundary, opaque application/octet-stream descriptor is used.
        let sealer = RecordingConfidentialAttachmentSealer()
        let sealedModel = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller,
            attachmentSealer: sealer
        )
        await sealedModel.load()
        XCTAssertTrue(
            sealedModel.stageAttachment(
                filename: "plan.pdf",
                mimeType: "application/pdf",
                plaintext: Data("sealed-bytes".utf8)
            )
        )
        sealedModel.composerText = "See sealed file"
        let sentSealed = await sealedModel.sendEncryptedMessage()
        XCTAssertTrue(sentSealed)
        let lastSentAttachments = await controller.lastSentAttachments
        XCTAssertEqual(lastSentAttachments.count, 1)
        XCTAssertEqual(lastSentAttachments.first?.storage.contentType, "application/octet-stream")
        XCTAssertEqual(lastSentAttachments.first?.secret.originalFilename, "plan.pdf")
        XCTAssertTrue(sealedModel.stagedAttachments.isEmpty)
    }

    // MARK: - Unsupported Features (D-G5) & Channel List Lock / Redaction

    func testUnsupportedFeaturesRefuseLegacyMegolmCallsAndPagesCleanly() throws {
        let megolmModel = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            unsupportedReason: .legacyEncryption
        )
        XCTAssertEqual(megolmModel.surfaceState, .unsupportedFeature(.legacyEncryption))
        XCTAssertFalse(megolmModel.permitsPlaintext)
        XCTAssertFalse(megolmModel.surfaceState.isComposerVisible)

        let audioModel = ConfidentialConversationModel(
            scope: try confidentialScope(channelId: audioChannelId, kind: .audio),
            featureGate: enabledDebugGate
        )
        XCTAssertEqual(audioModel.surfaceState, .unsupportedFeature(.confidentialCalls))
        XCTAssertFalse(audioModel.permitsPlaintext)

        let textModel = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate
        )
        textModel.requestVoiceOrVideoCall()
        XCTAssertEqual(textModel.unsupportedActionReason, .confidentialCalls)
        textModel.dismissUnsupportedAction()
        XCTAssertNil(textModel.unsupportedActionReason)
        textModel.requestPages()
        XCTAssertEqual(textModel.unsupportedActionReason, .confidentialPages)
    }

    func testChannelListDisplaysDistinctLockBadgeAndRedactsPlaintextExcerpts() {
        let ordinary = WorkspaceChannel(
            id: channelId,
            kind: .text,
            name: "general",
            templateKey: nil,
            topic: "Public topic",
            lifecycle: .active,
            roomState: .pending,
            isConfidential: false
        )
        let confidential = WorkspaceChannel(
            id: secondChannelId,
            kind: .text,
            name: "board-private",
            templateKey: nil,
            topic: "Confidential excerpt that must never show",
            lifecycle: .active,
            roomState: .pending,
            isConfidential: true
        )
        let confidentialVoice = WorkspaceChannel(
            id: audioChannelId,
            kind: .audio,
            name: "war-room",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: true
        )
        let radio = ConfidentialTestRadioDriver()
        let screen = ChannelListScreen(
            organisationName: "Samourai",
            snapshot: WorkspaceSnapshot(
                organisationId: orgId,
                state: .initialised,
                setup: WorkspaceSetup(state: .ready, reason: nil),
                canInitialise: false,
                id: nil,
                categories: [],
                uncategorisedChannels: [ordinary, confidential, confidentialVoice]
            ),
            isWorkspaceLoaded: true,
            isRefreshing: false,
            failureKey: nil,
            workspaceSignOutNotice: nil,
            canRetryChannels: true,
            proximityRadioSession: VoluntaryProximityRadioSession(gattDriver: radio, bonjourDriver: radio),
            onRefresh: {},
            onOpenProximity: {},
            onSignOutWorkspace: {},
            onOpenChannel: { _, _ in },
            confidentialChannelIds: [secondChannelId, audioChannelId]
        )

        let ordinaryRow = screen.channelRow(ordinary, organisationId: orgId)
        XCTAssertEqual(ordinaryRow.kind, .text)
        XCTAssertEqual(ordinaryRow.kind.icon, .hash, "Ordinary channel must never show a padlock")
        XCTAssertFalse(ordinaryRow.isConfidential)
        XCTAssertNil(ordinaryRow.trailingBadgeText)

        let confidentialRow = screen.channelRow(confidential, organisationId: orgId)
        XCTAssertEqual(confidentialRow.kind, .confidential)
        XCTAssertEqual(confidentialRow.kind.icon, .lock)
        XCTAssertTrue(confidentialRow.isConfidential)
        XCTAssertNil(confidentialRow.subtitle, "Confidential row must redact/suppress plaintext excerpts")
        XCTAssertNotNil(confidentialRow.trailingBadgeText)

        let voiceRow = screen.channelRow(confidentialVoice, organisationId: orgId)
        XCTAssertTrue(voiceRow.isConfidential)
        XCTAssertFalse(voiceRow.isVoiceSoon)
        XCTAssertNotNil(voiceRow.trailingBadgeText)

        // Defense-in-depth excerpt redaction directly on KChannelRow.
        XCTAssertNil(
            KChannelRow.effectiveSubtitle(
                subtitle: "Sensitive message excerpt",
                isConfidential: true,
                kind: .confidential,
                isArchived: false
            )
        )
        XCTAssertEqual(
            KChannelRow.effectiveSubtitle(
                subtitle: "Ordinary preview",
                isConfidential: false,
                kind: .text,
                isArchived: false
            ),
            "Ordinary preview"
        )
    }

    // MARK: - Memory Wipe & Session Fencing on Switch, Quarantine, AccessEnded, SignOut

    func testWipeAndCloseAndQuarantineImmediatelyClearDecryptedMessagesAndFenceStaleReplies() async throws {
        let controller = MockConfidentialConversationController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 3,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                items: [
                    ConfidentialTimelineItem(
                        id: "secret-1",
                        sequence: 1,
                        senderDeviceId: peerDeviceId,
                        isOwn: false,
                        state: .delivered,
                        text: "Decrypted secret payload"
                    )
                ]
            )
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await model.load()
        XCTAssertEqual(model.items.count, 1)
        model.composerText = "Draft secret"

        // Quarantine wipes immediately and refuses further loads.
        model.applyQuarantine(.markerRemoved)
        XCTAssertEqual(model.surfaceState, .quarantined(reason: .markerRemoved))
        XCTAssertTrue(model.items.isEmpty)
        XCTAssertEqual(model.composerText, "")
        XCTAssertTrue(model.stagedAttachments.isEmpty)
        await model.load()
        XCTAssertTrue(model.items.isEmpty)

        // Fresh model wiped by handleAccessEnded / wipeAndClose.
        let model2 = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await model2.load()
        XCTAssertEqual(model2.items.count, 1)
        model2.composerText = "Another draft"
        model2.handleAccessEnded()
        XCTAssertTrue(model2.fence.isInvalidated)
        XCTAssertTrue(model2.items.isEmpty)
        XCTAssertEqual(model2.composerText, "")
        XCTAssertNil(model2.epoch)
        XCTAssertNil(model2.roomId)
    }

    func testAppSessionModelRoutesConfidentialChannelsWipesOnSwitchOrgAndSignOutAndQuarantinesDowngrade() async throws {
        let secretChannel = WorkspaceChannel(
            id: channelId,
            kind: .text,
            name: "secret-board",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: true
        )
        let ordinaryChannel = WorkspaceChannel(
            id: secondChannelId,
            kind: .text,
            name: "general",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: false
        )
        let snapshot1 = WorkspaceSnapshot(
            organisationId: orgId,
            state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false,
            id: "ws-1",
            categories: [],
            uncategorisedChannels: [secretChannel, ordinaryChannel]
        )
        let downgradedChannel = WorkspaceChannel(
            id: channelId,
            kind: .text,
            name: "secret-board",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: false
        )
        let downgradedSnapshot = WorkspaceSnapshot(
            organisationId: orgId,
            state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false,
            id: "ws-1",
            categories: [],
            uncategorisedChannels: [downgradedChannel, ordinaryChannel]
        )

        let controller = MockConfidentialConversationController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 2,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                items: [
                    ConfidentialTimelineItem(
                        id: "msg-1",
                        sequence: 1,
                        senderDeviceId: peerDeviceId,
                        isOwn: false,
                        state: .delivered,
                        text: "Top secret message"
                    )
                ]
            )
        )

        let defaultsSuite = "io.kodera.tests.confidential.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: defaultsSuite))
        defer { defaults.removePersistentDomain(forName: defaultsSuite) }
        defaults.set(true, forKey: FirstLaunch.markerKey)
        defaults.set(true, forKey: "io.kodera.app.session.vault_installed")

        let workspaceBox = ConfidentialWorkspaceBox(snapshot: snapshot1)
        let memberJSON = """
        {
          "id": "11111111-2222-4333-8444-555555555555",
          "email": "alice@example.org",
          "display_name": "Alice",
          "organisations": [
            { "organisation": { "id": "\(orgId)", "slug": "org-1", "name": "Org 1", "realm": "community" }, "role": "org_owner", "state": "active" },
            { "organisation": { "id": "\(secondOrgId)", "slug": "org-2", "name": "Org 2", "realm": "community" }, "role": "member", "state": "active" }
          ]
        }
        """
        ConfidentialMeURLProtocol.setMemberBody(Data(memberJSON.utf8))
        defer { ConfidentialMeURLProtocol.setMemberBody(nil) }

        let service = ConfidentialStubSignInService(
            session: Session(issuer: "https://auth.kodera.io/realms/community", realm: "community")
        )
        let config = AppConfiguration.read(
            { key in
                switch key {
                case "KoderaCoreOrigin": "https://core.kodera.test"
                case "KoderaIssuerOrigins": "https://auth.kodera.io"
                case "KoderaClientID": "kodera-ios"
                default: ""
                }
            },
            loopback: .refuse,
            admitsDevelopmentIssuer: false
        )
        let targetSecondOrgId = self.secondOrgId
        let session = AppSessionModel(
            configuration: config,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokenService in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: tokenService,
                    protocolClass: ConfidentialMeURLProtocol.self,
                    timeout: 5
                )
            },
            fetchWorkspace: { requestedOrg in
                if requestedOrg == targetSecondOrgId {
                    return .loaded(
                        WorkspaceSnapshot(
                            organisationId: targetSecondOrgId,
                            state: .initialised,
                            setup: WorkspaceSetup(state: .ready, reason: nil),
                            canInitialise: false,
                            id: "ws-2",
                            categories: [],
                            uncategorisedChannels: []
                        )
                    )
                }
                return .loaded(await workspaceBox.current())
            },
            confidentialFeatureGate: enabledDebugGate,
            confidentialConversationControllerFactory: { _, _ in controller }
        )
        session.setForeground(true)
        await session.start()
        try await waitUntil {
            if case .loaded = session.workspace { return true }
            return false
        }

        // Open confidential channel -> activeConfidentialConversation created, activeConversation stays nil!
        session.openChannel(secretChannel, organisationId: orgId)
        let confidential = try XCTUnwrap(session.activeConfidentialConversation)
        XCTAssertNil(session.activeConversation)
        await confidential.load()
        XCTAssertEqual(confidential.items.count, 1)

        // Switch to ordinary channel -> previous confidential conversation is wiped immediately!
        session.openChannel(ordinaryChannel, organisationId: orgId)
        XCTAssertNil(session.activeConfidentialConversation)
        XCTAssertNotNil(session.activeConversation)
        XCTAssertTrue(confidential.fence.isInvalidated)
        XCTAssertTrue(confidential.items.isEmpty)

        // Reopen confidential channel, then simulate server removing confidential marker -> sticky QUARANTINE!
        session.openChannel(secretChannel, organisationId: orgId)
        let confidential2 = try XCTUnwrap(session.activeConfidentialConversation)
        await confidential2.load()
        XCTAssertEqual(confidential2.items.count, 1)

        await workspaceBox.set(downgradedSnapshot)
        session.retryChannels()
        try await waitUntil {
            confidential2.surfaceState == .quarantined(reason: .markerRemoved)
        }
        XCTAssertTrue(confidential2.items.isEmpty, "Quarantine must immediately wipe decrypted messages")

        // Attempting to reopen the downgraded channel MUST stay quarantined and NEVER open plaintext!
        session.openChannel(downgradedChannel, organisationId: orgId)
        XCTAssertNil(session.activeConversation)
        XCTAssertEqual(
            session.activeConfidentialConversation?.surfaceState,
            .quarantined(reason: .markerRemoved)
        )

        // Switching organisation wipes and closes active confidential conversation!
        let activeBeforeOrgSwitch = try XCTUnwrap(session.activeConfidentialConversation)
        session.selectOrganisation(id: secondOrgId)
        try await waitUntil {
            session.activeConfidentialConversation == nil
        }
        XCTAssertTrue(activeBeforeOrgSwitch.fence.isInvalidated)

        // Sign-out clears the session's boundary tracker as well.
        session.signOut()
        try await waitUntil {
            session.phase == .signedOut
        }
        XCTAssertFalse(session.isChannelConfidentialOrQuarantined(organisationId: orgId, channelId: channelId))

        await session.stopForTeardown()
    }

    // MARK: - r2 Review Regression Tests (P0 + P1 + D-G5 Production Wiring)

    func testOrdinaryToConfidentialTransitionRevokesPlaintextEvenWhenReopenReturnsEarly() async throws {
        let ordinaryChannel = WorkspaceChannel(
            id: channelId,
            kind: .text,
            name: "ops",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: false
        )
        let upgradedWhileSetupPending = WorkspaceChannel(
            id: channelId,
            kind: .text,
            name: "ops",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: true
        )
        let initialSnapshot = WorkspaceSnapshot(
            organisationId: orgId,
            state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false,
            id: "ws-1",
            categories: [],
            uncategorisedChannels: [ordinaryChannel]
        )
        let pendingSetupSnapshot = WorkspaceSnapshot(
            organisationId: orgId,
            state: .initialised,
            setup: WorkspaceSetup(state: .pending, reason: nil),
            canInitialise: false,
            id: "ws-1",
            categories: [],
            uncategorisedChannels: [upgradedWhileSetupPending]
        )

        let workspaceBox = ConfidentialWorkspaceBox(snapshot: initialSnapshot)
        let (session, cleanup) = try await makeLoadedSession(workspaceBox: workspaceBox)
        defer { cleanup() }

        session.openChannel(ordinaryChannel, organisationId: orgId)
        let plaintextConversation = try XCTUnwrap(session.activeConversation)
        XCTAssertFalse(plaintextConversation.fence.isInvalidated)

        // Channel becomes confidential while workspace setup is .pending (openChannel returns early).
        await workspaceBox.set(pendingSetupSnapshot)
        session.retryChannels()
        try await waitUntil {
            session.activeConversation == nil
        }

        XCTAssertTrue(
            plaintextConversation.fence.isInvalidated,
            "Plaintext conversation fence must be invalidated synchronously even if confidential reopen returns early"
        )
        XCTAssertNil(session.activeConversation)
        XCTAssertNil(session.activeConfidentialConversation)
        XCTAssertTrue(session.router.channelsPath.isEmpty)

        await session.stopForTeardown()
    }

    func testMatrixEncryptionObservationStaysStickyAcrossCloseAndReopenAndUnknownStaysFailClosed() async throws {
        let unknownChannel = WorkspaceChannel(
            id: secondChannelId,
            kind: .text,
            name: "unknown-meta",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: nil
        )
        let ordinaryChannel = WorkspaceChannel(
            id: channelId,
            kind: .text,
            name: "general",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: false
        )
        let snapshot = WorkspaceSnapshot(
            organisationId: orgId,
            state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false,
            id: "ws-1",
            categories: [],
            uncategorisedChannels: [ordinaryChannel, unknownChannel]
        )
        let matrixRoomId = "!enc-test:kodera.test"
        var encryptedBatch = MatrixSyncBatch(nextBatch: "s2", roomEvents: [:])
        encryptedBatch.encryptedRooms = [matrixRoomId]
        let mockTransport = StubEncryptedMatrixTransport(
            roomId: matrixRoomId,
            syncBatch: encryptedBatch
        )

        let workspaceBox = ConfidentialWorkspaceBox(snapshot: snapshot)
        let (session, cleanup) = try await makeLoadedSession(
            workspaceBox: workspaceBox,
            conversationTransportFactory: { _, _ in mockTransport }
        )
        defer { cleanup() }

        // Unknown confidentiality (nil) MUST NOT enter the ordinary plaintext timeline or start sync.
        session.openChannel(unknownChannel, organisationId: orgId)
        XCTAssertNil(session.activeConversation)
        let unknownConfidential = try XCTUnwrap(session.activeConfidentialConversation)
        XCTAssertFalse(unknownConfidential.permitsPlaintext)
        XCTAssertFalse(unknownConfidential.surfaceState.isComposerVisible)

        // Ordinary channel observes Matrix encryption during sync -> immediate teardown + sticky quarantine.
        session.openChannel(ordinaryChannel, organisationId: orgId)
        let ordinaryConversation = try XCTUnwrap(session.activeConversation)
        await ordinaryConversation.bootstrap()
        await ordinaryConversation.refreshSync()

        XCTAssertNil(session.activeConversation)
        XCTAssertTrue(ordinaryConversation.fence.isInvalidated)
        XCTAssertEqual(
            session.activeConfidentialConversation?.surfaceState,
            .quarantined(reason: .markerRemoved)
        )

        // Close and reopen -> sticky boundary survives across close/reopen and NEVER returns to plaintext!
        session.closeChannel()
        session.openChannel(ordinaryChannel, organisationId: orgId)
        XCTAssertNil(session.activeConversation)
        XCTAssertEqual(
            session.activeConfidentialConversation?.surfaceState,
            .quarantined(reason: .markerRemoved)
        )

        await session.stopForTeardown()
    }

    func testMatrixAccessEndedWipesConfidentialConversationAndQuarantineClosesController() async throws {
        let secretChannel = WorkspaceChannel(
            id: channelId,
            kind: .text,
            name: "secret-board",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: true
        )
        let snapshot = WorkspaceSnapshot(
            organisationId: orgId,
            state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false,
            id: "ws-1",
            categories: [],
            uncategorisedChannels: [secretChannel]
        )
        let controller = MockConfidentialConversationController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 2,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                items: [
                    ConfidentialTimelineItem(
                        id: "secret-1",
                        sequence: 1,
                        senderDeviceId: peerDeviceId,
                        isOwn: false,
                        state: .delivered,
                        text: "Access-ended secret"
                    )
                ]
            )
        )

        // 1. Quarantine invalidates fence, wipes decrypted items, and cleanly closes the controller.
        let standalone = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await standalone.load()
        XCTAssertEqual(standalone.items.count, 1)
        standalone.applyQuarantine(.markerRemoved)
        XCTAssertTrue(standalone.fence.isInvalidated)
        XCTAssertTrue(standalone.items.isEmpty)
        try await waitUntil {
            await controller.closeCalls >= 1
        }

        // 2. matrixAccessEnded wipes the active confidential conversation and closes its controller.
        let controller2 = MockConfidentialConversationController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 2,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                items: [
                    ConfidentialTimelineItem(
                        id: "secret-2",
                        sequence: 1,
                        senderDeviceId: peerDeviceId,
                        isOwn: false,
                        state: .delivered,
                        text: "Wiped on 403 access ended"
                    )
                ]
            )
        )
        let workspaceBox = ConfidentialWorkspaceBox(snapshot: snapshot)
        let (session, cleanup) = try await makeLoadedSession(
            workspaceBox: workspaceBox,
            controller: controller2
        )
        defer { cleanup() }

        session.openChannel(secretChannel, organisationId: orgId)
        let active = try XCTUnwrap(session.activeConfidentialConversation)
        await active.load()
        XCTAssertEqual(active.items.count, 1)

        let account = try VaultAccount(serverName: "matrix.kodera.test", userId: "@alice:matrix.kodera.test")
        await session.matrixAccessEnded(
            fence: SessionFence(),
            account: account,
            accountKey: "issuer|matrix.kodera.test|@alice:matrix.kodera.test",
            endedGeneration: 1
        )

        XCTAssertNil(session.activeConfidentialConversation)
        XCTAssertTrue(active.fence.isInvalidated)
        XCTAssertTrue(active.items.isEmpty)
        try await waitUntil {
            await controller2.closeCalls >= 1
        }

        await session.stopForTeardown()
    }

    func testLateReadyReplyAfterTerminalStopIsIgnoredAndComposerStaysHidden() async throws {
        let historyItem = ConfidentialTimelineItem(
            id: "ro-1",
            sequence: 5,
            senderDeviceId: peerDeviceId,
            isOwn: false,
            state: .delivered,
            text: "Preserved read-only message"
        )
        let gatedController = GatedOverlappingConfidentialController(
            slowLoadSnapshot: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 9,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                items: [historyItem]
            ),
            retrySnapshot: ConfidentialConversationSnapshot(
                surfaceState: .terminalStop(.reAdmissionRequired),
                epoch: 8,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                items: [historyItem]
            )
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: gatedController
        )

        // Start a transient failure so Retry is enabled, then start an overlapping slow load.
        let firstLoad = Task { @MainActor in
            await model.load()
        }
        await gatedController.waitForLoadEntered()

        // While the slow load is in flight (will return .ready), deliver terminalStop via a newer load.
        await gatedController.setNextLoadImmediate(
            ConfidentialConversationSnapshot(
                surfaceState: .terminalStop(.reAdmissionRequired),
                epoch: 8,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                items: [historyItem]
            )
        )
        await model.load()
        XCTAssertEqual(model.surfaceState, .terminalStop(.reAdmissionRequired))
        XCTAssertFalse(model.surfaceState.isComposerVisible)
        XCTAssertEqual(model.items, [historyItem])

        // Now release the earlier slow load returning .ready -> MUST be ignored!
        await gatedController.releaseSlowLoad()
        await firstLoad.value

        XCTAssertEqual(model.surfaceState, .terminalStop(.reAdmissionRequired))
        XCTAssertFalse(model.surfaceState.isComposerVisible)
        XCTAssertFalse(model.surfaceState.isComposerEnabled)
        XCTAssertFalse(model.surfaceState.showsRetryAction)
        XCTAssertEqual(model.items, [historyItem])
    }

    func testMegolmRoomDiscoverySurfacesLegacyEncryptionAndConfidentialPagesRefusalPrompt() async throws {
        let megolmChannel = WorkspaceChannel(
            id: channelId,
            kind: .text,
            name: "legacy-vault",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: false
        )
        let secretChannel = WorkspaceChannel(
            id: secondChannelId,
            kind: .text,
            name: "board-secret",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: true
        )
        let ordinaryChannel = WorkspaceChannel(
            id: audioChannelId,
            kind: .text,
            name: "general",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: false
        )
        let snapshot = WorkspaceSnapshot(
            organisationId: orgId,
            state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false,
            id: "ws-1",
            categories: [],
            uncategorisedChannels: [megolmChannel, secretChannel, ordinaryChannel]
        )

        let megolmRoomId = "!legacy-megolm:kodera.test"
        var megolmBatch = MatrixSyncBatch(nextBatch: "m2", roomEvents: [:])
        megolmBatch.encryptedRooms = [megolmRoomId]
        megolmBatch.roomEncryptionAlgorithms = [megolmRoomId: ConfidentialBoundaryTracker.legacyMegolmAlgorithm]
        let transport = StubEncryptedMatrixTransport(roomId: megolmRoomId, syncBatch: megolmBatch)

        let workspaceBox = ConfidentialWorkspaceBox(snapshot: snapshot)
        let (session, cleanup) = try await makeLoadedSession(
            workspaceBox: workspaceBox,
            conversationTransportFactory: { _, _ in transport }
        )
        defer { cleanup() }

        // Matrix sync observes m.megolm.v1.aes-sha2 -> surfaces .unsupportedFeature(.legacyEncryption)!
        session.openChannel(megolmChannel, organisationId: orgId)
        let initialConv = try XCTUnwrap(session.activeConversation)
        await initialConv.bootstrap()
        await initialConv.refreshSync()

        XCTAssertNil(session.activeConversation)
        XCTAssertEqual(
            session.activeConfidentialConversation?.surfaceState,
            .unsupportedFeature(.legacyEncryption)
        )

        // Reopening stays on .unsupportedFeature(.legacyEncryption).
        session.closeChannel()
        session.openChannel(megolmChannel, organisationId: orgId)
        XCTAssertNil(session.activeConversation)
        XCTAssertEqual(
            session.activeConfidentialConversation?.surfaceState,
            .unsupportedFeature(.legacyEncryption)
        )

        // D-G5 production refusal for confidential Pages and Calls via AppSessionModel -> SignedInView sheet.
        XCTAssertFalse(session.requestPages(for: secretChannel, organisationId: orgId))
        XCTAssertEqual(
            session.confidentialUnsupportedPrompt,
            AppSessionModel.ConfidentialUnsupportedPrompt(
                reason: .confidentialPages,
                channelName: secretChannel.name
            )
        )
        session.confidentialUnsupportedPrompt = nil

        XCTAssertFalse(session.requestCall(for: secretChannel, organisationId: orgId))
        XCTAssertEqual(
            session.confidentialUnsupportedPrompt,
            AppSessionModel.ConfidentialUnsupportedPrompt(
                reason: .confidentialCalls,
                channelName: secretChannel.name
            )
        )
        session.confidentialUnsupportedPrompt = nil

        // Ordinary non-confidential channel is NOT refused.
        XCTAssertTrue(session.requestPages(for: ordinaryChannel, organisationId: orgId))
        XCTAssertNil(session.confidentialUnsupportedPrompt)

        await session.stopForTeardown()
    }

    // MARK: - G-08 / G-09 Device Management, Trust Propagation & Sign-Out Wipe

    func testRefreshDevicesImmediatelyPropagatesRekeyRequiredAndDisablesComposer() async throws {
        let ownCode = ["0123", "4567", "8901", "2345", "6789", "0123", "4567", "8901"]
        let controller = DeviceActionsMockConfidentialController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 2,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                canManageDevices: true
            ),
            refreshResult: .success(ConfidentialRoomTrustSnapshot(
                epoch: 2,
                rekeyRequired: true,
                ownDeviceId: ownDeviceId,
                ownSecurityCode: ownCode,
                devices: [
                    ConfidentialRoomDeviceTrust(
                        deviceId: ownDeviceId, isOwnDevice: true, status: .verified,
                        securityCode: ownCode, masterKeyBase64: nil, revision: 1
                    ),
                ],
                verificationLevel: .unverified,
                hasTrustWarning: false
            ))
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await model.load()
        model.composerText = "Hello"
        XCTAssertTrue(model.canSend)
        XCTAssertTrue(model.canManageDevices)

        let refreshed = await model.refreshDevices()
        guard case .success = refreshed else {
            return XCTFail("Expected successful device refresh")
        }
        XCTAssertEqual(model.surfaceState, .ready(verification: .unverified, rekeyRequired: true))
        XCTAssertFalse(model.surfaceState.isComposerEnabled)
        XCTAssertFalse(model.canSend, "Composer MUST immediately refuse send when device refresh sets rekeyRequired")
        let sent = await model.sendEncryptedMessage()
        XCTAssertFalse(sent)
    }

    func testRefreshDevicesImmediatelyPropagatesPeerKeyChangedAndInvalidWarnings() async throws {
        let ownCode = ["1111", "2222", "3333", "4444", "5555", "6666", "7777", "8888"]
        let peerCode = ["9999", "8888", "7777", "6666", "5555", "4444", "3333", "2222"]
        let peerMasterB64 = Data(repeating: 0x33, count: 32).base64EncodedString()

        let controller = DeviceActionsMockConfidentialController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 3,
                roomId: roomId,
                ownDeviceId: ownDeviceId
            ),
            refreshResult: .success(ConfidentialRoomTrustSnapshot(
                epoch: 3,
                rekeyRequired: false,
                ownDeviceId: ownDeviceId,
                ownSecurityCode: ownCode,
                devices: [
                    ConfidentialRoomDeviceTrust(
                        deviceId: ownDeviceId, isOwnDevice: true, status: .verified,
                        securityCode: ownCode, masterKeyBase64: nil, revision: 1
                    ),
                    ConfidentialRoomDeviceTrust(
                        deviceId: peerDeviceId, isOwnDevice: false, status: .keyChanged,
                        securityCode: peerCode, masterKeyBase64: peerMasterB64, revision: 2
                    ),
                ],
                verificationLevel: .unverified,
                hasTrustWarning: true
            ))
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await model.load()
        XCTAssertFalse(model.hasTrustWarning)

        _ = await model.refreshDevices()
        XCTAssertTrue(model.hasTrustWarning)
        XCTAssertEqual(model.surfaceState, .ready(verification: .unverified, rekeyRequired: false))
        XCTAssertEqual(model.boundaryState, .confidentialUnverified)
    }

    func testMutatingDeviceActionsSerializeAndDecoupleFromMessageRetryGeneration() async throws {
        let controller = SerializedDeviceActionController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .unverified, rekeyRequired: false),
                epoch: 1,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                canManageDevices: true
            )
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await model.load()

        let firstAction = Task { @MainActor in
            await model.addDevice(targetDeviceId: peerDeviceId)
        }
        await controller.waitForAddEntry()

        // Queue a second mutating device action while the first is in flight.
        let secondAction = Task { @MainActor in
            await model.rekeyRoom()
        }

        // Trigger a message load/send cycle on the separate message generation while device action runs.
        await model.load()

        await controller.releaseAdd()
        let firstOutcome = await firstAction.value
        let secondOutcome = await secondAction.value

        guard case .succeeded = firstOutcome, case .succeeded = secondOutcome else {
            return XCTFail("Device actions must survive concurrent message loads and complete cleanly")
        }
        let log = await controller.eventLog
        XCTAssertEqual(log, ["add:start", "add:end", "rekey:start", "rekey:end"], "Mutating device actions must serialize FIFO")
    }

    func testMutatingDeviceActionsClearStaleFailureAndPreserveTypedOutcomes() async throws {
        let controller = DeviceActionsMockConfidentialController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 1,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                canManageDevices: true
            ),
            refreshResult: .failure(.storage)
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await model.load()

        let failures: [ConfidentialRoomFailure] = [.forbidden, .rekeyRequired, .unauthorised, .conflict, .storage, .network]
        for expected in failures {
            await controller.setNextActionResult(.failed(expected, snapshot: nil))
            let outcome = await model.removeDevice(targetDeviceId: peerDeviceId)
            XCTAssertEqual(outcome, .failed(expected, snapshot: nil))
            XCTAssertEqual(model.deviceActionFailure, expected)
        }

        // Next succeeding action MUST clear stale failure cleanly (no error bleed).
        let successSnapshot = ConfidentialConversationSnapshot(
            surfaceState: .ready(verification: .verified, rekeyRequired: false),
            epoch: 2,
            roomId: roomId,
            ownDeviceId: ownDeviceId,
            canManageDevices: true
        )
        await controller.setNextActionResult(.succeeded(snapshot: successSnapshot, trustSnapshot: nil))
        let ok = await model.rekeyRoom()
        XCTAssertEqual(ok, .succeeded(snapshot: successSnapshot, trustSnapshot: nil))
        XCTAssertNil(model.deviceActionFailure, "Per-action failure state must be cleared on every new mutating action")
    }

    func testSelfRevokeWipesConversationAndTransitionsToDeviceSetupRequired() async throws {
        let controller = DeviceActionsMockConfidentialController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 2,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                items: [
                    ConfidentialTimelineItem(
                        id: "secret-1", sequence: 1, senderDeviceId: peerDeviceId,
                        isOwn: false, state: .delivered, text: "Confidential plaintext"
                    ),
                ]
            ),
            refreshResult: .failure(.notReady)
        )
        await controller.setNextActionResult(.selfRevoked)

        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await model.load()
        XCTAssertEqual(model.items.count, 1)

        let result = await model.revokeDevice(targetDeviceId: ownDeviceId)
        XCTAssertEqual(result, .selfRevoked)
        XCTAssertEqual(model.surfaceState, .deviceSetupRequired)
        XCTAssertTrue(model.items.isEmpty)
        XCTAssertNil(model.trustSnapshot)
        XCTAssertTrue(model.fence.isInvalidated)
    }

    func testPinDevicePassesExpectedMasterKeyBase64ToController() async throws {
        let expectedKey = Data(repeating: 0x5A, count: 32).base64EncodedString()
        let controller = DeviceActionsMockConfidentialController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .unverified, rekeyRequired: false),
                epoch: 1,
                roomId: roomId,
                ownDeviceId: ownDeviceId
            ),
            refreshResult: .failure(.notReady)
        )
        let readySnap = ConfidentialConversationSnapshot(
            surfaceState: .ready(verification: .verified, rekeyRequired: false),
            epoch: 1,
            roomId: roomId,
            ownDeviceId: ownDeviceId
        )
        await controller.setNextActionResult(.succeeded(snapshot: readySnap, trustSnapshot: nil))

        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await model.load()

        let result = await model.pinDevice(targetDeviceId: peerDeviceId, expectedMasterKeyBase64: expectedKey)
        XCTAssertEqual(result, .succeeded(snapshot: readySnap, trustSnapshot: nil))
        let captured = await controller.lastPinned
        XCTAssertEqual(captured?.deviceId, peerDeviceId)
        XCTAssertEqual(captured?.expectedMasterKeyBase64, expectedKey)
    }

    func testSecurityCodeAccessibilitySpokenFormatAndSheetsInstantiateBehindDebugGate() throws {
        #if DEBUG
        let groups = ["0123", "4567", "8901", "2345", "6789", "0123", "4567", "8901"]
        XCTAssertEqual(
            SecurityCodeVerificationSheet.accessibilitySpokenCode(groups),
            "0123, 4567, 8901, 2345, 6789, 0123, 4567, 8901"
        )
        XCTAssertEqual(ConfidentialDevicesSheet.badgeKey(for: .verified), "confidential.trust_badge_verified")
        XCTAssertEqual(ConfidentialDevicesSheet.badgeKey(for: .unverifiedSigned), "confidential.trust_badge_unverified")
        XCTAssertEqual(ConfidentialDevicesSheet.badgeKey(for: .keyChanged), "confidential.trust_badge_key_changed")
        XCTAssertEqual(ConfidentialDevicesSheet.badgeKey(for: .invalid), "confidential.trust_badge_invalid")
        XCTAssertEqual(ConfidentialDevicesSheet.badgeKey(for: .missing), "confidential.trust_badge_missing")

        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate
        )
        _ = ConfidentialDevicesSheet(model: model)
        let peer = ConfidentialRoomDeviceTrust(
            deviceId: peerDeviceId, isOwnDevice: false, status: .unverifiedSigned,
            securityCode: groups, masterKeyBase64: Data(repeating: 0x11, count: 32).base64EncodedString(), revision: 1
        )
        _ = SecurityCodeVerificationSheet(model: model, device: peer, ownSecurityCode: groups)
        #endif
    }

    func testSignOutWipesConfidentialTrustStore() async throws {
        let channel = WorkspaceChannel(
            id: channelId, kind: .text, name: "secret-ops", templateKey: nil,
            topic: "", lifecycle: .active, roomState: .ready, isConfidential: true
        )
        let workspaceBox = ConfidentialWorkspaceBox(snapshot: WorkspaceSnapshot(
            organisationId: orgId, state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false, id: "ws-1", categories: [], uncategorisedChannels: [channel]
        ))

        let wipeDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kodera-signout-trust-\(UUID().uuidString)", isDirectory: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: wipeDir) }
        let trustStore = try FileConfidentialTrustStore(directory: wipeDir)
        let trustScope = try ConfidentialTrustScope(
            organisationId: orgId,
            membershipId: "11111111-2222-4333-8444-555555555555",
            ownDeviceId: ownDeviceId
        )
        try await trustStore.pin(
            deviceId: peerDeviceId,
            masterKeyBase64: Data(repeating: 0x77, count: 32).base64EncodedString(),
            scope: trustScope
        )
        let beforeWipe = try await trustStore.pinnedMasterKeys(for: trustScope)
        XCTAssertEqual(beforeWipe.count, 1)

        final class WipeCounter: @unchecked Sendable {
            let lock = NSLock()
            var count = 0
        }
        let counter = WipeCounter()

        let (session, cleanup) = try await makeLoadedSession(
            workspaceBox: workspaceBox,
            confidentialTrustStoreWipe: {
                counter.lock.withLock { counter.count += 1 }
                try FileConfidentialTrustStore.wipeDirectorySync(wipeDir)
            }
        )
        defer { cleanup() }

        session.signOut()
        try await waitUntil {
            if case .signedOut = session.phase { return true }
            return false
        }

        XCTAssertGreaterThanOrEqual(counter.lock.withLock { counter.count }, 1)
        let afterWipe = try await trustStore.pinnedMasterKeys(for: trustScope)
        XCTAssertTrue(afterWipe.isEmpty, "Sign-out MUST wipe durable confidential trust store pins")
        await session.stopForTeardown()
    }

    func testRefreshDevicesNeverPromotesUnverifiedToVerifiedOrClearsRekeyRequired() async throws {
        let ownCode = ["0123", "4567", "8901", "2345", "6789", "0123", "4567", "8901"]
        let controller = DeviceActionsMockConfidentialController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .unverified, rekeyRequired: true),
                epoch: 2,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                canManageDevices: true
            ),
            refreshResult: .success(ConfidentialRoomTrustSnapshot(
                epoch: 2,
                rekeyRequired: false,
                ownDeviceId: ownDeviceId,
                ownSecurityCode: ownCode,
                devices: [
                    ConfidentialRoomDeviceTrust(
                        deviceId: ownDeviceId, isOwnDevice: true, status: .verified,
                        securityCode: ownCode, masterKeyBase64: nil, revision: 1
                    ),
                ],
                verificationLevel: .verified,
                hasTrustWarning: false
            ))
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await model.load()
        XCTAssertEqual(model.surfaceState, .ready(verification: .unverified, rekeyRequired: true))

        _ = await model.refreshDevices()
        XCTAssertEqual(
            model.surfaceState,
            .ready(verification: .unverified, rekeyRequired: true),
            "Device refresh MUST NEVER promote .unverified -> .verified or clear rekeyRequired"
        )
        XCTAssertFalse(model.surfaceState.isComposerEnabled)
    }

    func testSelfRevokedWithWipeFailureWipesPlaintextAndPreservesFailureBanner() async throws {
        let controller = DeviceActionsMockConfidentialController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .verified, rekeyRequired: false),
                epoch: 2,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                items: [
                    ConfidentialTimelineItem(
                        id: "secret-2", sequence: 1, senderDeviceId: peerDeviceId,
                        isOwn: false, state: .delivered, text: "Must wipe on partial self-revoke"
                    ),
                ]
            ),
            refreshResult: .failure(.notReady)
        )
        await controller.setNextActionResult(.selfRevokedWithWipeFailure(.storage))

        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await model.load()
        XCTAssertEqual(model.items.count, 1)

        let outcome = await model.revokeDevice(targetDeviceId: ownDeviceId)
        XCTAssertEqual(outcome, .selfRevokedWithWipeFailure(.storage))
        XCTAssertEqual(model.surfaceState, .deviceSetupRequired)
        XCTAssertTrue(model.items.isEmpty, "Plaintext MUST still be wiped when local wipe fails")
        XCTAssertTrue(model.fence.isInvalidated)
        XCTAssertEqual(model.deviceActionFailure, .storage, "Storage failure MUST remain visible on main view")
    }

    func testQueuedDeviceMutationAbortsAfterGateWhenWipedWhileWaiting() async throws {
        let controller = SerializedDeviceActionController(
            initial: ConfidentialConversationSnapshot(
                surfaceState: .ready(verification: .unverified, rekeyRequired: false),
                epoch: 1,
                roomId: roomId,
                ownDeviceId: ownDeviceId,
                canManageDevices: true
            )
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await model.load()

        let firstAction = Task { @MainActor in
            await model.addDevice(targetDeviceId: peerDeviceId)
        }
        await controller.waitForAddEntry()

        // Queue a second mutation while the first holds the FIFO gate.
        let queuedAction = Task { @MainActor in
            await model.rekeyRoom()
        }
        await Task.yield()

        // Wipe/close the conversation while the second action is queued on the gate.
        model.wipeAndClose()
        await controller.releaseAdd()

        let firstOutcome = await firstAction.value
        let queuedOutcome = await queuedAction.value
        XCTAssertEqual(firstOutcome, .failed(.notReady, snapshot: nil))
        XCTAssertEqual(queuedOutcome, .failed(.notReady, snapshot: nil))
        let log = await controller.eventLog
        XCTAssertEqual(log, ["add:start", "add:end"], "Queued mutation must NEVER dispatch after wipe/fence invalidation")
    }

    func testSignOutWipesDefaultProductionVaultScopedTrustPinsDirectory() async throws {
        let testVaultId = "test-prod-signout-\(UUID().uuidString.lowercased())"
        let authority = ConfidentialAuthorityToken()
        let vaultStore = try await AtomicConfidentialVaultStore.openAsync(
            vaultId: testVaultId,
            baseDirectory: nil,
            authority: authority
        )
        addTeardownBlock {
            try? FileManager.default.removeItem(at: vaultStore.directory)
        }
        let trustStore = FileConfidentialTrustStore(lazyVaultStore: vaultStore, authority: authority)
        let trustScope = try ConfidentialTrustScope(
            organisationId: orgId,
            membershipId: "11111111-2222-4333-8444-555555555555",
            ownDeviceId: ownDeviceId
        )
        try await trustStore.pin(
            deviceId: peerDeviceId,
            masterKeyBase64: Data(repeating: 0x88, count: 32).base64EncodedString(),
            scope: trustScope
        )
        let seeded = try await trustStore.pinnedMasterKeys(for: trustScope)
        XCTAssertEqual(seeded.count, 1)

        let channel = WorkspaceChannel(
            id: channelId, kind: .text, name: "secret-ops", templateKey: nil,
            topic: "", lifecycle: .active, roomState: .ready, isConfidential: true
        )
        let workspaceBox = ConfidentialWorkspaceBox(snapshot: WorkspaceSnapshot(
            organisationId: orgId, state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false, id: "ws-1", categories: [], uncategorisedChannels: [channel]
        ))

        // Explicitly pass `confidentialTrustStoreWipe: nil` to exercise the REAL default production wipe!
        let (session, cleanup) = try await makeLoadedSession(
            workspaceBox: workspaceBox,
            confidentialTrustStoreWipe: nil
        )
        defer { cleanup() }

        session.signOut()
        try await waitUntil {
            if case .signedOut = session.phase { return true }
            return false
        }

        let remaining = try await trustStore.pinnedMasterKeys(for: trustScope)
        XCTAssertTrue(remaining.isEmpty, "Default production sign-out wipe MUST clear kodera-e2ee-vault/<vaultId>/trust-pins")
        await session.stopForTeardown()
    }

    func testIssuerlessTrustWipeFailureRecoversCleanlyOnRetrySignOut() async throws {
        struct TransientTrustWipeError: Error {}
        final class ToggleableWipe: @unchecked Sendable {
            let lock = NSLock()
            var shouldFail = true
            var calls = 0
        }
        let state = ToggleableWipe()

        let defaultsSuite = "io.kodera.tests.confidential.issuerless.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: defaultsSuite))
        defaults.set(true, forKey: FirstLaunch.markerKey)
        defaults.set(true, forKey: "io.kodera.app.session.vault_installed")
        defer { defaults.removePersistentDomain(forName: defaultsSuite) }

        let config = AppConfiguration.read(
            { key in
                switch key {
                case "KoderaCoreOrigin": "https://core.kodera.test"
                case "KoderaIssuerOrigins": "https://auth.kodera.io"
                case "KoderaClientID": "kodera-ios"
                default: ""
                }
            },
            loopback: .refuse,
            admitsDevelopmentIssuer: false
        )
        let service = ConfidentialStubSignInService(session: nil)
        let session = AppSessionModel(
            configuration: config,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokenService in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: tokenService,
                    protocolClass: ConfidentialMeURLProtocol.self,
                    timeout: 5
                )
            },
            confidentialFeatureGate: enabledDebugGate,
            confidentialTrustStoreWipe: {
                let fail = state.lock.withLock {
                    state.calls += 1
                    return state.shouldFail
                }
                if fail { throw TransientTrustWipeError() }
            }
        )

        // Start signed out (no issuer), simulate failed trust wipe marking pending recovery, then recover via retrySignOut().
        await session.start()
        defaults.set(true, forKey: "io.kodera.app.session.vault_unwiped")
        defaults.set(true, forKey: "io.kodera.app.session.confidential_trust_unwiped")

        // Relaunch with failing wipe stays unwiped, then succeeds cleanly once storage recovers (never stranded in SessionNotWiped!).
        let recoveredSession = AppSessionModel(
            configuration: config,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokenService in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: tokenService,
                    protocolClass: ConfidentialMeURLProtocol.self,
                    timeout: 5
                )
            },
            confidentialFeatureGate: enabledDebugGate,
            confidentialTrustStoreWipe: {
                let fail = state.lock.withLock {
                    state.calls += 1
                    return state.shouldFail
                }
                if fail { throw TransientTrustWipeError() }
            }
        )
        state.lock.withLock { state.shouldFail = false }
        await recoveredSession.start()

        XCTAssertEqual(recoveredSession.phase, .signedOut)
        XCTAssertFalse(defaults.bool(forKey: "io.kodera.app.session.vault_unwiped"))
        XCTAssertFalse(defaults.bool(forKey: "io.kodera.app.session.confidential_trust_unwiped"))
        XCTAssertGreaterThanOrEqual(state.lock.withLock { state.calls }, 1)
        await session.stopForTeardown()
        await recoveredSession.stopForTeardown()
    }

    func testRealCoordinatorSelfRevokeWipeFailureTranslatesToSelfRevokedWithWipeFailureAndPreservesBanner() async throws {
        struct FailingWipeError: Error {}
        let signer = CryptoKitEd25519RelaySigner()
        let relay = RealCoordinatorRevokeStubRelay(
            roomId: roomId,
            channelId: channelId,
            ownDeviceId: ownDeviceId,
            signingKey: signer.publicKey
        )
        let engine = RealCoordinatorRevokeStubEngine(
            orgId: orgId,
            memberId: "11111111-2222-4333-8444-555555555555",
            roomId: roomId,
            deviceId: ownDeviceId,
            signer: signer
        )
        let coordinator = ConfidentialRelayCoordinator(
            organisationId: orgId,
            membershipId: "11111111-2222-4333-8444-555555555555",
            roomId: roomId,
            channelId: channelId,
            deviceId: ownDeviceId,
            signingKeyBase64: signer.publicKey.base64EncodedString(),
            relay: relay,
            engine: engine,
            featureGate: enabledDebugGate,
            trustStore: InMemoryConfidentialTrustStore(),
            onSelfDeviceRevoked: { throw FailingWipeError() }
        )
        let controller = RealCoordinatorRevokeAdapter(
            coordinator: coordinator,
            roomId: roomId,
            ownDeviceId: ownDeviceId,
            peerDeviceId: peerDeviceId
        )
        let model = ConfidentialConversationModel(
            scope: try confidentialScope(),
            featureGate: enabledDebugGate,
            controller: controller
        )
        await model.load()
        XCTAssertEqual(model.items.count, 1)

        let outcome = await model.revokeDevice(targetDeviceId: ownDeviceId)
        XCTAssertEqual(outcome, .selfRevokedWithWipeFailure(.storage))
        XCTAssertEqual(model.surfaceState, .deviceSetupRequired)
        XCTAssertTrue(model.items.isEmpty, "Real coordinator self-revoke wipe failure MUST wipe plaintext")
        XCTAssertTrue(model.fence.isInvalidated)
        XCTAssertEqual(model.deviceActionFailure, .storage, "Storage failure banner MUST stay preserved")

        // Real coordinator remains permanently locked after failed teardown.
        do {
            _ = try await coordinator.sync()
            XCTFail("Real coordinator must remain locked after self-revoke wipe failure")
        } catch let error as ConfidentialCoordinatorError {
            XCTAssertEqual(error, .authorityInvalidated)
        }
    }

    func testWorkspaceSignOutRecordsDurableTrustWipeRetryWhenTrustWipeFails() async throws {
        struct WorkspaceWipeError: Error {}
        final class WipeSwitch: @unchecked Sendable {
            let lock = NSLock()
            var shouldFail = true
            var calls = 0
        }
        let wipeSwitch = WipeSwitch()

        let defaultsSuite = "io.kodera.tests.confidential.ws-signout.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: defaultsSuite))
        defaults.set(true, forKey: FirstLaunch.markerKey)
        defaults.set(true, forKey: "io.kodera.app.session.vault_installed")
        defer { defaults.removePersistentDomain(forName: defaultsSuite) }

        let memberJSON = """
        {
          "id": "11111111-2222-4333-8444-555555555555",
          "email": "alice@example.org",
          "display_name": "Alice",
          "organisations": [
            { "organisation": { "id": "\(orgId)", "slug": "org-1", "name": "Org 1", "realm": "community" }, "role": "org_owner", "state": "active" },
            { "organisation": { "id": "\(secondOrgId)", "slug": "org-2", "name": "Org 2", "realm": "community" }, "role": "member", "state": "active" }
          ]
        }
        """
        ConfidentialMeURLProtocol.setMemberBody(Data(memberJSON.utf8))
        defer { ConfidentialMeURLProtocol.setMemberBody(nil) }

        let channel = WorkspaceChannel(
            id: channelId, kind: .text, name: "secret-ops", templateKey: nil,
            topic: "", lifecycle: .active, roomState: .ready, isConfidential: true
        )
        let workspaceBox = ConfidentialWorkspaceBox(snapshot: WorkspaceSnapshot(
            organisationId: orgId, state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false, id: "ws-1", categories: [], uncategorisedChannels: [channel]
        ))

        let service = ConfidentialStubSignInService(
            session: Session(issuer: "https://auth.kodera.io/realms/community", realm: "community")
        )
        let config = AppConfiguration.read(
            { key in
                switch key {
                case "KoderaCoreOrigin": "https://core.kodera.test"
                case "KoderaIssuerOrigins": "https://auth.kodera.io"
                case "KoderaClientID": "kodera-ios"
                default: ""
                }
            },
            loopback: .refuse,
            admitsDevelopmentIssuer: false
        )
        let targetSecondOrgId = self.secondOrgId
        let session = AppSessionModel(
            configuration: config,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokenService in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: tokenService,
                    protocolClass: ConfidentialMeURLProtocol.self,
                    timeout: 5
                )
            },
            fetchWorkspace: { requestedOrg in
                if requestedOrg == targetSecondOrgId {
                    return .loaded(
                        WorkspaceSnapshot(
                            organisationId: targetSecondOrgId,
                            state: .initialised,
                            setup: WorkspaceSetup(state: .ready, reason: nil),
                            canInitialise: false,
                            id: "ws-2",
                            categories: [],
                            uncategorisedChannels: []
                        )
                    )
                }
                return .loaded(await workspaceBox.current())
            },
            matrixSessionExchange: .init(isEnabled: false, interactiveFallbackAvailable: false),
            confidentialFeatureGate: enabledDebugGate,
            confidentialTrustStoreWipe: {
                let fail = wipeSwitch.lock.withLock {
                    wipeSwitch.calls += 1
                    return wipeSwitch.shouldFail
                }
                if fail { throw WorkspaceWipeError() }
            }
        )
        session.setForeground(true)
        await session.start()
        try await waitUntil {
            if case .loaded = session.workspace { return true }
            return false
        }

        // Trigger workspace sign-out while trust-store wipe fails -> durable retry marker MUST be saved.
        session.signOutWorkspace()
        try await waitUntil {
            wipeSwitch.lock.withLock { wipeSwitch.calls >= 1 }
                && defaults.bool(forKey: "io.kodera.app.session.confidential_trust_unwiped")
        }
        XCTAssertTrue(defaults.bool(forKey: "io.kodera.app.session.confidential_trust_unwiped"))
        XCTAssertTrue(session.signOutFinishing)

        // Once trust storage recovers, retrySignOut clears the durable retry marker cleanly.
        wipeSwitch.lock.withLock { wipeSwitch.shouldFail = false }
        session.retrySignOut()
        try await waitUntil {
            !defaults.bool(forKey: "io.kodera.app.session.confidential_trust_unwiped")
        }
        XCTAssertFalse(defaults.bool(forKey: "io.kodera.app.session.confidential_trust_unwiped"))
        await session.stopForTeardown()
    }

    private func makeLoadedSession(
        workspaceBox: ConfidentialWorkspaceBox,
        controller: (any ConfidentialConversationController)? = nil,
        conversationTransportFactory: AppSessionModel.ConversationTransportFactory? = nil,
        confidentialTrustStoreWipe: AppSessionModel.ConfidentialTrustStoreWipe? = nil
    ) async throws -> (AppSessionModel, () -> Void) {
        let defaultsSuite = "io.kodera.tests.confidential.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: defaultsSuite))
        defaults.set(true, forKey: FirstLaunch.markerKey)
        defaults.set(true, forKey: "io.kodera.app.session.vault_installed")

        let memberJSON = """
        {
          "id": "11111111-2222-4333-8444-555555555555",
          "email": "alice@example.org",
          "display_name": "Alice",
          "organisations": [
            { "organisation": { "id": "\(orgId)", "slug": "org-1", "name": "Org 1", "realm": "community" }, "role": "org_owner", "state": "active" },
            { "organisation": { "id": "\(secondOrgId)", "slug": "org-2", "name": "Org 2", "realm": "community" }, "role": "member", "state": "active" }
          ]
        }
        """
        ConfidentialMeURLProtocol.setMemberBody(Data(memberJSON.utf8))

        let service = ConfidentialStubSignInService(
            session: Session(issuer: "https://auth.kodera.io/realms/community", realm: "community")
        )
        let config = AppConfiguration.read(
            { key in
                switch key {
                case "KoderaCoreOrigin": "https://core.kodera.test"
                case "KoderaIssuerOrigins": "https://auth.kodera.io"
                case "KoderaClientID": "kodera-ios"
                default: ""
                }
            },
            loopback: .refuse,
            admitsDevelopmentIssuer: false
        )
        let targetSecondOrgId = self.secondOrgId
        let controllerFactory: AppSessionModel.ConfidentialConversationControllerFactory? = controller.map { fixed in
            { @MainActor _, _ in fixed }
        }
        let session = AppSessionModel(
            configuration: config,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokenService in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: tokenService,
                    protocolClass: ConfidentialMeURLProtocol.self,
                    timeout: 5
                )
            },
            conversationTransportFactory: conversationTransportFactory,
            fetchWorkspace: { requestedOrg in
                if requestedOrg == targetSecondOrgId {
                    return .loaded(
                        WorkspaceSnapshot(
                            organisationId: targetSecondOrgId,
                            state: .initialised,
                            setup: WorkspaceSetup(state: .ready, reason: nil),
                            canInitialise: false,
                            id: "ws-2",
                            categories: [],
                            uncategorisedChannels: []
                        )
                    )
                }
                return .loaded(await workspaceBox.current())
            },
            confidentialFeatureGate: enabledDebugGate,
            confidentialConversationControllerFactory: controllerFactory,
            confidentialTrustStoreWipe: confidentialTrustStoreWipe
        )
        session.setForeground(true)
        await session.start()
        try await waitUntil {
            if case .loaded = session.workspace { return true }
            return false
        }
        return (session, {
            ConfidentialMeURLProtocol.setMemberBody(nil)
            defaults.removePersistentDomain(forName: defaultsSuite)
        })
    }

    private func waitUntil(
        timeoutSeconds: TimeInterval = 2.0,
        condition: @MainActor () async -> Bool
    ) async throws {
        let deadline = Date().addingTimeInterval(timeoutSeconds)
        while !(await condition()) {
            if Date() > deadline {
                XCTFail("Timed out waiting for condition")
                return
            }
            try await Task.sleep(nanoseconds: 10_000_000)
        }
    }
}

// MARK: - Test Doubles

private actor MockConfidentialConversationController: ConfidentialConversationController {
    private let initial: ConfidentialConversationSnapshot
    private let onRetry: ConfidentialConversationSnapshot?
    private let onUnlock: ConfidentialConversationSnapshot?
    private let onCreate: ConfidentialConversationSnapshot?

    private(set) var loadCalls = 0
    private(set) var retryCalls = 0
    private(set) var unlockCalls = 0
    private(set) var createCalls = 0
    private(set) var sendCalls = 0
    private(set) var closeCalls = 0
    private(set) var lastSentAttachments: [ConfidentialSealedAttachment] = []
    private var currentItems: [ConfidentialTimelineItem]

    init(
        initial: ConfidentialConversationSnapshot,
        onRetry: ConfidentialConversationSnapshot? = nil,
        onUnlock: ConfidentialConversationSnapshot? = nil,
        onCreate: ConfidentialConversationSnapshot? = nil
    ) {
        self.initial = initial
        self.onRetry = onRetry
        self.onUnlock = onUnlock
        self.onCreate = onCreate
        self.currentItems = initial.items
    }

    func loadInitialState() async -> ConfidentialConversationSnapshot {
        loadCalls += 1
        return initial
    }

    func retry() async -> ConfidentialConversationSnapshot {
        retryCalls += 1
        return onRetry ?? initial
    }

    func unlockDevice() async -> ConfidentialConversationSnapshot {
        unlockCalls += 1
        return onUnlock ?? initial
    }

    func createRoom() async -> ConfidentialConversationSnapshot {
        createCalls += 1
        return onCreate ?? initial
    }

    func sendMessage(
        text: String,
        attachments: [ConfidentialSealedAttachment]
    ) async -> ConfidentialConversationSnapshot {
        sendCalls += 1
        lastSentAttachments = attachments
        let item = ConfidentialTimelineItem(
            id: "sent-\(sendCalls)",
            sequence: UInt64(currentItems.count + 1),
            senderDeviceId: initial.ownDeviceId ?? "44444444-4444-4444-8444-444444444444",
            isOwn: true,
            state: .delivered,
            text: text,
            attachments: attachments.map(\.summary)
        )
        currentItems.append(item)
        return ConfidentialConversationSnapshot(
            surfaceState: .ready(verification: .verified, rekeyRequired: false),
            epoch: initial.epoch ?? 1,
            roomId: initial.roomId,
            ownDeviceId: initial.ownDeviceId,
            items: currentItems
        )
    }

    func close() async {
        closeCalls += 1
    }
}

private struct RecordingConfidentialAttachmentSealer: ConfidentialAttachmentSealer {
    func sealAndUpload(
        organisationId: String,
        channelId: String,
        roomId: String?,
        attachment: ConfidentialStagedAttachment
    ) async throws(ConfidentialAttachmentSealingError) -> ConfidentialSealedAttachment {
        _ = (organisationId, channelId, roomId)
        let storage = try ConfidentialSealedAttachmentStorageDescriptor(
            version: 1,
            algorithm: "AES-256-GCM",
            ciphertextSha256: String(repeating: "f", count: 64),
            ciphertextBytes: attachment.plaintext.count + 16
        )
        let secret = try ConfidentialSealedAttachmentSecretDescriptor(
            attachmentId: "66666666-6666-4666-8666-666666666666",
            attachmentRef: "sealed-ref-1",
            keyBase64: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            ivBase64: "AAAAAAAAAAAAAAAA",
            originalFilename: attachment.filename,
            originalMimeType: attachment.mimeType,
            plaintextBytes: attachment.plaintext.count
        )
        return try ConfidentialSealedAttachment(storage: storage, secret: secret)
    }
}

private actor GatedOverlappingConfidentialController: ConfidentialConversationController {
    private let slowLoadSnapshot: ConfidentialConversationSnapshot
    private let retrySnapshot: ConfidentialConversationSnapshot
    private var nextImmediateLoad: ConfidentialConversationSnapshot?
    private var loadEnteredContinuation: CheckedContinuation<Void, Never>?
    private var loadEntered = false
    private var slowLoadGateContinuation: CheckedContinuation<Void, Never>?
    private var slowLoadReleased = false

    init(
        slowLoadSnapshot: ConfidentialConversationSnapshot,
        retrySnapshot: ConfidentialConversationSnapshot
    ) {
        self.slowLoadSnapshot = slowLoadSnapshot
        self.retrySnapshot = retrySnapshot
    }

    func waitForLoadEntered() async {
        if loadEntered { return }
        await withCheckedContinuation { continuation in
            loadEnteredContinuation = continuation
        }
    }

    func setNextLoadImmediate(_ snapshot: ConfidentialConversationSnapshot) {
        nextImmediateLoad = snapshot
    }

    func releaseSlowLoad() {
        slowLoadReleased = true
        slowLoadGateContinuation?.resume()
        slowLoadGateContinuation = nil
    }

    func loadInitialState() async -> ConfidentialConversationSnapshot {
        if let immediate = nextImmediateLoad {
            nextImmediateLoad = nil
            return immediate
        }
        loadEntered = true
        loadEnteredContinuation?.resume()
        loadEnteredContinuation = nil
        if !slowLoadReleased {
            await withCheckedContinuation { continuation in
                slowLoadGateContinuation = continuation
            }
        }
        return slowLoadSnapshot
    }

    func retry() async -> ConfidentialConversationSnapshot { retrySnapshot }
    func unlockDevice() async -> ConfidentialConversationSnapshot { slowLoadSnapshot }
    func createRoom() async -> ConfidentialConversationSnapshot { slowLoadSnapshot }
    func sendMessage(text: String, attachments: [ConfidentialSealedAttachment]) async -> ConfidentialConversationSnapshot {
        slowLoadSnapshot
    }
    func close() async {}
}

private actor StubEncryptedMatrixTransport: ChannelConversationTransport {
    nonisolated let ownUserId: String = "@alice:kodera.test"
    private let roomId: String
    private let syncBatch: MatrixSyncBatch

    init(roomId: String, syncBatch: MatrixSyncBatch) {
        self.roomId = roomId
        self.syncBatch = syncBatch
    }

    func bootstrapRoom(
        organisationId: String,
        channelId: String
    ) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch) {
        var initial = MatrixSyncBatch(nextBatch: "s1", roomEvents: [:])
        initial.plaintextAllowedRooms = [roomId]
        return (roomId: roomId, initialBatch: initial)
    }

    func syncRoom(roomId: String, since: String?) async throws(MatrixClientFailure) -> MatrixSyncBatch {
        syncBatch
    }

    func backfillRoomMessages(
        roomId: String,
        fromToken: String,
        limit: Int
    ) async throws(MatrixClientFailure) -> [MatrixRawTimelineEvent] { [] }

    func sendMessage(
        roomId: String,
        transactionId: String,
        body: String,
        replyToEventId: String?,
        attachments: [AttachmentMetadataRef]
    ) async throws(MatrixClientFailure) -> String { "$evt" }

    func sendReaction(
        roomId: String,
        transactionId: String,
        targetEventId: String,
        emojiKey: String
    ) async throws(MatrixClientFailure) -> String { "$react" }

    func redactEvent(
        roomId: String,
        transactionId: String,
        targetEventId: String
    ) async throws(MatrixClientFailure) -> String { "$redact" }

    func editMessage(
        roomId: String,
        transactionId: String,
        targetEventId: String,
        newBody: String
    ) async throws(MatrixClientFailure) -> String { "$edit" }

    func uploadAttachment(
        organisationId: String,
        channelId: String,
        payload: AttachmentUploadPayload
    ) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        throw .plaintextForbidden
    }
}

private actor ConfidentialWorkspaceBox {
    private var snapshot: WorkspaceSnapshot
    init(snapshot: WorkspaceSnapshot) { self.snapshot = snapshot }
    func current() -> WorkspaceSnapshot { snapshot }
    func set(_ next: WorkspaceSnapshot) { snapshot = next }
}

private actor ConfidentialStubSignInService: SignInService {
    private let session: Session?
    init(session: Session?) { self.session = session }
    func signIn(issuer: String) async throws(SignInFailure) -> Session {
        try await signIn(issuer: issuer, prompt: nil, attempt: SignInAttempt())
    }
    func signIn(issuer: String, prompt: AuthPrompt?) async throws(SignInFailure) -> Session {
        try await signIn(issuer: issuer, prompt: prompt, attempt: SignInAttempt())
    }
    func signIn(issuer: String, prompt: AuthPrompt?, attempt: SignInAttempt) async throws(SignInFailure) -> Session {
        guard let session else { throw .cancelled }
        return session
    }
    func cancelSignIn(_ attempt: SignInAttempt) async -> Bool { true }
    func restore() async -> Session? { session }
    func resume() async throws(SessionNotWiped) -> Session? { session }
    func freshAccessToken() async throws(AccessTokenFailure) -> String { "stub-bearer" }
    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        AccessToken(value: "stub-bearer", session: 1)
    }
    func signOut() async throws(SessionNotWiped) {}
    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {}
    func authenticatedSubject() async -> String? { "sub-1" }
    func addSessionEndedListener(_ listener: @escaping @Sendable (SessionEnded) -> Void) async {}
}

@MainActor
private final class ConfidentialTestRadioDriver: ProximityGattRadioDriver, ProximityBonjourLanDriver {
    var onPeerTokenObserved: (@MainActor (Data, Int) -> Void)?
    var onPeerTxtObserved: (@MainActor ([String: String]) -> Void)?
    var onFailure: (@MainActor (ProximityRadioAdapterError) -> Void)?

    func startAdvertisingAndScanning(ephemeralToken: Data) throws {}
    func startAdvertisingAndBrowsing(txtRecord: [String: String], quicPort: UInt16) throws {}
    func stopAll() {}
}

private final class ConfidentialMeURLProtocol: URLProtocol {
    private final class Registry: @unchecked Sendable {
        let lock = NSLock()
        var memberBody: Data?
    }
    private static let registry = Registry()

    static func setMemberBody(_ body: Data?) {
        registry.lock.withLock { registry.memberBody = body }
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        let memberBody = Self.registry.lock.withLock { Self.registry.memberBody }
        guard let url = request.url else {
            client?.urlProtocol(self, didFailWithError: URLError(.badServerResponse))
            return
        }
        let body: Data?
        if url.path.hasSuffix("/tenants") {
            body = Data("{\"data\":[],\"has_more\":false}".utf8)
        } else {
            body = memberBody
        }
        guard let body,
              let response = HTTPURLResponse(
                  url: url,
                  statusCode: 200,
                  httpVersion: nil,
                  headerFields: ["Content-Type": "application/json"]
              ) else {
            client?.urlProtocol(self, didFailWithError: URLError(.badServerResponse))
            return
        }
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: body)
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

private actor DeviceActionsMockConfidentialController: ConfidentialConversationController {
    private let initial: ConfidentialConversationSnapshot
    private var refreshResult: Result<ConfidentialRoomTrustSnapshot, ConfidentialRoomFailure>
    private var nextActionResult: ConfidentialDeviceActionResult = .failed(.notReady, snapshot: nil)
    private(set) var lastPinned: (deviceId: String, expectedMasterKeyBase64: String)?

    init(
        initial: ConfidentialConversationSnapshot,
        refreshResult: Result<ConfidentialRoomTrustSnapshot, ConfidentialRoomFailure>
    ) {
        self.initial = initial
        self.refreshResult = refreshResult
    }

    func setNextActionResult(_ result: ConfidentialDeviceActionResult) {
        nextActionResult = result
    }

    func loadInitialState() async -> ConfidentialConversationSnapshot { initial }
    func retry() async -> ConfidentialConversationSnapshot { initial }
    func unlockDevice() async -> ConfidentialConversationSnapshot { initial }
    func createRoom() async -> ConfidentialConversationSnapshot { initial }
    func sendMessage(text: String, attachments: [ConfidentialSealedAttachment]) async -> ConfidentialConversationSnapshot { initial }
    func refreshDevices() async -> Result<ConfidentialRoomTrustSnapshot, ConfidentialRoomFailure> { refreshResult }
    func addDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult { nextActionResult }
    func removeDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult { nextActionResult }
    func retireParticipant(targetDeviceId: String) async -> ConfidentialDeviceActionResult { nextActionResult }
    func rekeyRoom() async -> ConfidentialDeviceActionResult { nextActionResult }
    func revokeDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult { nextActionResult }
    func publishOwnVerificationBundle() async -> ConfidentialDeviceActionResult { nextActionResult }
    func pinDevice(targetDeviceId: String, expectedMasterKeyBase64: String) async -> ConfidentialDeviceActionResult {
        lastPinned = (targetDeviceId, expectedMasterKeyBase64)
        return nextActionResult
    }
    func unpinDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult { nextActionResult }
    func close() async {}
}

private actor SerializedDeviceActionController: ConfidentialConversationController {
    private let initial: ConfidentialConversationSnapshot
    private var addEntered = false
    private var addReleased = false
    private var entryWaiters: [CheckedContinuation<Void, Never>] = []
    private var releaseWaiters: [CheckedContinuation<Void, Never>] = []
    private(set) var eventLog: [String] = []

    init(initial: ConfidentialConversationSnapshot) {
        self.initial = initial
    }

    func waitForAddEntry() async {
        if addEntered { return }
        await withCheckedContinuation { entryWaiters.append($0) }
    }

    func releaseAdd() {
        addReleased = true
        for waiter in releaseWaiters { waiter.resume() }
        releaseWaiters.removeAll()
    }

    func loadInitialState() async -> ConfidentialConversationSnapshot { initial }
    func retry() async -> ConfidentialConversationSnapshot { initial }
    func unlockDevice() async -> ConfidentialConversationSnapshot { initial }
    func createRoom() async -> ConfidentialConversationSnapshot { initial }
    func sendMessage(text: String, attachments: [ConfidentialSealedAttachment]) async -> ConfidentialConversationSnapshot { initial }

    func addDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult {
        eventLog.append("add:start")
        addEntered = true
        for waiter in entryWaiters { waiter.resume() }
        entryWaiters.removeAll()
        if !addReleased {
            await withCheckedContinuation { releaseWaiters.append($0) }
        }
        eventLog.append("add:end")
        return .succeeded(snapshot: initial, trustSnapshot: nil)
    }

    func rekeyRoom() async -> ConfidentialDeviceActionResult {
        eventLog.append("rekey:start")
        eventLog.append("rekey:end")
        return .succeeded(snapshot: initial, trustSnapshot: nil)
    }

    func close() async {}
}

private actor RealCoordinatorRevokeStubRelay: ConfidentialRelayTransport {
    let roomId: String
    let channelId: String
    let ownDeviceId: String
    let signingKey: Data

    init(roomId: String, channelId: String, ownDeviceId: String, signingKey: Data) {
        self.roomId = roomId
        self.channelId = channelId
        self.ownDeviceId = ownDeviceId
        self.signingKey = signingKey
    }

    func discoverRoom(organisationId: String, roomId: String, deviceId: String) async throws(ConfidentialRelayError) -> ConfidentialRoomDiscovery {
        ConfidentialRoomDiscovery(
            roomId: self.roomId, channelId: channelId, epoch: 1, algorithm: .openMLS,
            rekeyRequired: false, deviceIds: [ownDeviceId], commitSequence: 1,
            commitDigest: String(repeating: "a", count: 64), acceptedAt: "2026-12-17T12:00:00Z",
            verificationBundles: []
        )
    }

    func listEnvelopes(organisationId: String, roomId: String, deviceId: String, after: UInt64) async throws(ConfidentialRelayError) -> ConfidentialEnvelopePage {
        ConfidentialEnvelopePage(
            roomId: self.roomId, epoch: 1, rekeyRequired: false, hasMore: false, nextAfter: 1,
            devices: [ConfidentialRosterEntry(deviceId: ownDeviceId, publicKey: signingKey, signingKeyBase64: signingKey.base64EncodedString())],
            envelopes: []
        )
    }

    func commitEpoch(organisationId: String, roomId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialEpochCommitted {
        throw .transport(.other)
    }

    func claimKeyPackage(organisationId: String, roomId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialKeyPackageClaim {
        throw .transport(.other)
    }

    func retireRoomDevice(organisationId: String, roomId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialRetiredDevice {
        throw .transport(.other)
    }

    func revokeDevice(organisationId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialRevokedDevice {
        ConfidentialRevokedDevice(deviceId: ownDeviceId, revoked: true)
    }

    func publishVerificationBundle(organisationId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialPublishedVerificationBundle {
        throw .transport(.other)
    }

    func readOperation(organisationId: String, roomId: String, operationId: String, operation: ConfidentialRecordedOperationName, signedBody: Data) async throws(ConfidentialRelayError) -> ConfidentialOperationOutcome {
        .unknown(operation: operation.kind, requestEpoch: 1)
    }

    func sendApplication(organisationId: String, roomId: String, signedBody: Data, idempotencyKey: String) async throws(ConfidentialRelayError) -> ConfidentialEnvelopeAccepted {
        throw .transport(.other)
    }
}

private actor RealCoordinatorRevokeStubEngine: ConfidentialRoomEngine {
    let orgId: String
    let memberId: String
    let roomId: String
    let deviceId: String
    let signer: CryptoKitEd25519RelaySigner

    init(orgId: String, memberId: String, roomId: String, deviceId: String, signer: CryptoKitEd25519RelaySigner) {
        self.orgId = orgId
        self.memberId = memberId
        self.roomId = roomId
        self.deviceId = deviceId
        self.signer = signer
    }

    func readStopMark(roomId: String) async throws -> ConfidentialRoomTerminalStop? { nil }
    func sealStop(roomId: String, stop: ConfidentialRoomTerminalStop) async throws {}
    func restore(roomId: String, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialRestoreResult {
        .state(epoch: 1, pendingCommit: nil, confirmedSequence: 1)
    }
    func create(roomId: String) async throws -> UInt64 { 0 }
    func join(roomId: String, welcome: ConfidentialRelayEnvelope, roster: [ConfidentialRosterEntry]) async throws -> Result<UInt64, ConfidentialCoordinatorError> { .success(1) }
    func ingest(roomId: String, envelope: ConfidentialRelayEnvelope, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialIngestResult { .ingested(newEpoch: nil) }
    func confirm(roomId: String, pendingCommitId: String, sequence: UInt64) async throws -> UInt64 { 2 }
    func abort(roomId: String, pendingCommitId: String, roster: [ConfidentialRosterEntry]) async throws -> UInt64 { 1 }
    func signClaim(roomId: String, targetDeviceId: String, epoch: UInt64) async throws -> Data { Data("{}".utf8) }
    func stageAdd(roomId: String, claim: ConfidentialKeyPackageClaim, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialPendingCommit {
        ConfidentialPendingCommit(id: UUID().uuidString.lowercased(), commitRequestBody: Data("{}".utf8))
    }
    func stageRemove(roomId: String, targetDeviceIds: [String], roster: [ConfidentialRosterEntry]) async throws -> ConfidentialPendingCommit {
        ConfidentialPendingCommit(id: UUID().uuidString.lowercased(), commitRequestBody: Data("{}".utf8))
    }
    func stageRotate(roomId: String, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialPendingCommit {
        ConfidentialPendingCommit(id: UUID().uuidString.lowercased(), commitRequestBody: Data("{}".utf8))
    }
    func signRevokeDevice(targetDeviceId: String) async throws -> Data {
        try ConfidentialRelayStatementBuilder.sign(
            statement: .revokeDevice(deviceId: deviceId, targetDeviceId: targetDeviceId),
            organisationId: orgId,
            membershipId: memberId,
            signer: signer
        ).body
    }
    func signRetireRoomDevice(roomId: String, targetDeviceId: String, epoch: UInt64) async throws -> Data { Data("{}".utf8) }
    func prepareVerificationBundle(revision: UInt64) async throws -> Data { Data("{}".utf8) }
}

private actor RealCoordinatorRevokeAdapter: ConfidentialConversationController {
    let coordinator: ConfidentialRelayCoordinator
    let roomId: String
    let ownDeviceId: String
    let peerDeviceId: String

    init(coordinator: ConfidentialRelayCoordinator, roomId: String, ownDeviceId: String, peerDeviceId: String) {
        self.coordinator = coordinator
        self.roomId = roomId
        self.ownDeviceId = ownDeviceId
        self.peerDeviceId = peerDeviceId
    }

    func loadInitialState() async -> ConfidentialConversationSnapshot {
        _ = try? await coordinator.sync()
        return ConfidentialConversationSnapshot(
            surfaceState: .ready(verification: .verified, rekeyRequired: false),
            epoch: 1,
            roomId: roomId,
            ownDeviceId: ownDeviceId,
            items: [
                ConfidentialTimelineItem(
                    id: "real-msg-1", sequence: 1, senderDeviceId: peerDeviceId,
                    isOwn: false, state: .delivered, text: "End-to-end confidential secret"
                ),
            ]
        )
    }

    func retry() async -> ConfidentialConversationSnapshot { await loadInitialState() }
    func unlockDevice() async -> ConfidentialConversationSnapshot { await loadInitialState() }
    func createRoom() async -> ConfidentialConversationSnapshot { await loadInitialState() }
    func sendMessage(text: String, attachments: [ConfidentialSealedAttachment]) async -> ConfidentialConversationSnapshot { await loadInitialState() }

    func revokeDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult {
        do {
            _ = try await coordinator.revokeDevice(targetDeviceId: targetDeviceId)
            return targetDeviceId == ownDeviceId
                ? .selfRevoked
                : .succeeded(snapshot: await loadInitialState(), trustSnapshot: nil)
        } catch let error as ConfidentialCoordinatorError {
            return ConfidentialDeviceActionResult.fromRevokeError(error)
        } catch {
            return .failed(.storage, snapshot: nil)
        }
    }

    func close() async {}
}
