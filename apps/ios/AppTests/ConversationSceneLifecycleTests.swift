import Foundation
import SwiftUI
import XCTest
import KoderaDomain
@testable import Kodera
@testable import KoderaClient

/// A first channel load can be waiting on the member in the sign-in sheet. Leaving the foreground must not cancel
/// it, and a load that fails must say so instead of showing an empty room.
@MainActor
final class ConversationSceneLifecycleTests: XCTestCase {
    private let orgId = "11111111-1111-4111-8111-111111111111"

    func testOnlyBackgroundTakesTheSceneOutOfTheForeground() {
        XCTAssertTrue(AppSessionModel.sceneActivity(for: .active) == (visible: true, interactive: true))
        // A system alert, the sign-in sheet or Control Center: still visible, not interactive.
        XCTAssertTrue(AppSessionModel.sceneActivity(for: .inactive) == (visible: true, interactive: false))
        XCTAssertTrue(AppSessionModel.sceneActivity(for: .background) == (visible: false, interactive: false))
    }

    func testInactiveSceneDuringFirstLoadKeepsTheLoadAndTheLoop() async throws {
        let transport = GatedConversationTransport()
        let model = ChannelConversationModel(scope: try scope(), transport: transport)
        defer { model.clear() }
        model.startSyncLoop()
        let entered = await waitUntil { await transport.bootstrapCalls == 1 }
        XCTAssertTrue(entered, "the first load never started")

        // The sign-in consent alert moves the scene to .inactive while the first load waits on the member.
        model.setForeground(AppSessionModel.sceneActivity(for: .inactive).visible)
        XCTAssertTrue(model.isForeground)
        XCTAssertTrue(model.isSyncLoopRunning)

        await transport.releaseBootstrap()
        let loaded = await waitUntil { !model.messages.isEmpty }
        XCTAssertTrue(loaded)
        let cancelled = await transport.bootstrapSawCancellation
        XCTAssertFalse(cancelled)
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue"])
        XCTAssertEqual(model.syncStateKey, "conversation.status_live")
        XCTAssertNil(model.timelinePlaceholder)
        XCTAssertTrue(model.isSyncLoopRunning, "the live loop keeps running after the first load")
    }

    func testLeavingForegroundDuringFirstLoadDoesNotCancelIt() async throws {
        let transport = GatedConversationTransport()
        let model = ChannelConversationModel(scope: try scope(), transport: transport)
        defer { model.clear() }
        model.startSyncLoop()
        let entered = await waitUntil { await transport.bootstrapCalls == 1 }
        XCTAssertTrue(entered, "the first load never started")

        // Background, e.g. the member switches to a password manager while the sign-in sheet is open.
        model.setForeground(false)
        await transport.releaseBootstrap()
        let finished = await waitUntil { await transport.bootstrapsFinished == 1 }
        XCTAssertTrue(finished, "the first load never returned")
        let cancelled = await transport.bootstrapSawCancellation
        XCTAssertFalse(cancelled, "leaving the foreground cancelled the first load, which closes the sign-in sheet")
        let loaded = await waitUntil { !model.messages.isEmpty }
        XCTAssertTrue(loaded)
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue"])

        // The deferred stop applies once the load returns: no polling in the background.
        let stopped = await waitUntil { !model.isSyncLoopRunning }
        XCTAssertTrue(stopped, "the loop kept running in the background")
        let syncsInBackground = await transport.syncCalls
        XCTAssertEqual(syncsInBackground, 0)

        model.setForeground(true)
        XCTAssertTrue(model.isSyncLoopRunning)
        let resumed = await waitUntil { await transport.syncCalls >= 1 }
        XCTAssertTrue(resumed, "returning to the foreground did not resume the live loop")
        let loads = await transport.bootstrapCalls
        XCTAssertEqual(loads, 1)
    }

    func testReturningDuringFirstLoadKeepsOneLoop() async throws {
        let transport = GatedConversationTransport()
        let model = ChannelConversationModel(scope: try scope(), transport: transport)
        defer { model.clear() }
        model.startSyncLoop()
        let entered = await waitUntil { await transport.bootstrapCalls == 1 }
        XCTAssertTrue(entered)
        model.setForeground(false)
        model.setForeground(true)
        await transport.releaseBootstrap()
        let loaded = await waitUntil { !model.messages.isEmpty }
        XCTAssertTrue(loaded)
        XCTAssertTrue(model.isSyncLoopRunning, "the withdrawn stop still ended the loop")
        let loads = await transport.bootstrapCalls
        XCTAssertEqual(loads, 1)
    }

    func testBackgroundStopsTheLiveLoopAndActiveResumesIt() async throws {
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let model = ChannelConversationModel(scope: try scope(), transport: transport)
        defer { model.clear() }
        model.startSyncLoop()
        let loaded = await waitUntil { !model.messages.isEmpty }
        XCTAssertTrue(loaded)
        XCTAssertTrue(model.isSyncLoopRunning)

        model.setForeground(AppSessionModel.sceneActivity(for: .background).visible)
        XCTAssertFalse(model.isSyncLoopRunning, "background must stop polling at once")
        let syncsBefore = await transport.syncCalls

        model.setForeground(AppSessionModel.sceneActivity(for: .active).visible)
        XCTAssertTrue(model.isSyncLoopRunning)
        let resumed = await waitUntil { await transport.syncCalls > syncsBefore }
        XCTAssertTrue(resumed)
    }

    func testFailedFirstLoadShowsAnErrorWithRetryNotAnEmptyRoom() async throws {
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        await transport.failBootstrap(.serviceUnavailable)
        let model = ChannelConversationModel(scope: try scope(), transport: transport)
        defer { model.clear() }
        XCTAssertEqual(model.timelinePlaceholder, .loading, "nothing has loaded yet: never an empty room")

        model.startSyncLoop()
        let failed = await waitUntil { model.loadFailed }
        XCTAssertTrue(failed)
        XCTAssertEqual(model.timelinePlaceholder, .failed)
        XCTAssertNotEqual(model.timelinePlaceholder, .empty)
        XCTAssertEqual(model.syncStateKey, "conversation.status_offline")
        // A failed load waits for the member: retrying on its own would reopen the sign-in sheet in a loop.
        let stopped = await waitUntil { !model.isSyncLoopRunning }
        XCTAssertTrue(stopped)
        let loads = await transport.bootstrapCalls
        XCTAssertEqual(loads, 1)

        await transport.failBootstrap(nil)
        model.reload()
        let loaded = await waitUntil { !model.messages.isEmpty }
        XCTAssertTrue(loaded)
        XCTAssertFalse(model.loadFailed)
        XCTAssertNil(model.timelinePlaceholder)
        XCTAssertTrue(model.isSyncLoopRunning, "a successful retry resumes the live loop")
    }

    func testMissingConversationServiceShowsAnErrorNotAnEmptyRoom() async throws {
        let model = ChannelConversationModel(scope: try scope())
        defer { model.clear() }
        model.startSyncLoop()
        let failed = await waitUntil { model.loadFailed }
        XCTAssertTrue(failed)
        XCTAssertEqual(model.timelinePlaceholder, .failed)
        let stopped = await waitUntil { !model.isSyncLoopRunning }
        XCTAssertTrue(stopped)
    }

    func testLoadedRoomWithoutMessagesIsEmpty() async throws {
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        await transport.emptyRoom()
        let model = ChannelConversationModel(scope: try scope(), transport: transport)
        defer { model.clear() }
        model.startSyncLoop()
        let live = await waitUntil { model.syncStateKey == "conversation.status_live" }
        XCTAssertTrue(live)
        XCTAssertEqual(model.timelinePlaceholder, .empty)
    }

    func testConversationStatusCopyIsPlainAndPromisesNoAutomaticResend() throws {
        let keys = ["conversation.load_failed", "conversation.load_retry", "conversation.status_offline",
                    "conversation.status_connecting", "conversation.status_live", "conversation.empty_timeline"]
        for language in ["fr", "en"] {
            let path = try XCTUnwrap(Bundle.main.path(forResource: language, ofType: "lproj"), language)
            let bundle = try XCTUnwrap(Bundle(path: path))
            for key in keys {
                let value = bundle.localizedString(forKey: key, value: nil, table: nil)
                XCTAssertNotEqual(value, key, "\(language) lacks \(key)")
                for jargon in ["Matrix", "sync", "Sync", "file locale", "queued"] {
                    XCTAssertFalse(value.contains(jargon), "\(language) \(key): \(value)")
                }
            }
        }
    }

    // MARK: Helpers

    private func scope() throws -> ChannelConversationScope {
        let channel = WorkspaceChannel(id: "22222222-2222-4222-8222-222222222222", kind: .text, name: "general",
                                       templateKey: nil, topic: "", lifecycle: .active, roomState: .ready,
                                       isConfidential: false)
        return try XCTUnwrap(ChannelConversationScope(organisationId: orgId, channel: channel))
    }

    private func waitUntil(timeout: TimeInterval = 5, _ condition: @MainActor () async -> Bool) async -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if await condition() { return true }
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        return await condition()
    }
}

/// Holds each room load until released, like a sign-in sheet waiting on the member; cancellation ends it, as
/// cancelling the sheet does.
private actor GatedConversationTransport: ChannelConversationTransport {
    nonisolated let ownUserId = "@member:community.kodera.test"
    private let roomId = "!general:community.kodera.test"
    private(set) var bootstrapCalls = 0
    private(set) var bootstrapsFinished = 0
    private(set) var bootstrapSawCancellation = false
    private(set) var syncCalls = 0
    private var releasedBootstraps = 0
    private var holdsBootstrap = true
    private var bootstrapFailure: MatrixClientFailure?
    private var welcomeMessages = true

    func releaseBootstrap() { releasedBootstraps += 1 }
    func stopHolding() { holdsBootstrap = false }
    func failBootstrap(_ failure: MatrixClientFailure?) { bootstrapFailure = failure }
    func emptyRoom() { welcomeMessages = false }

    func bootstrapRoom(organisationId: String, channelId: String)
        async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch) {
        bootstrapCalls += 1
        defer { bootstrapsFinished += 1 }
        if holdsBootstrap {
            let call = bootstrapCalls
            while releasedBootstraps < call && !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_000_000)
            }
        }
        if Task.isCancelled {
            bootstrapSawCancellation = true
            throw .signedOut
        }
        if let bootstrapFailure { throw bootstrapFailure }
        let events = welcomeMessages ? [MatrixRawTimelineEvent(
            type: "m.room.message", eventId: "$welcome", sender: "@guide:community.kodera.test",
            originServerTs: 1_700_000_000_000, msgtype: "m.text", body: "Bienvenue"
        )] : []
        var batch = MatrixSyncBatch(nextBatch: "s1", roomEvents: [roomId: events])
        batch.plaintextAllowedRooms = [roomId]
        return (roomId, batch)
    }

    func syncRoom(roomId: String, since: String?) async throws(MatrixClientFailure) -> MatrixSyncBatch {
        syncCalls += 1
        var batch = MatrixSyncBatch(nextBatch: "s\(syncCalls + 1)", roomEvents: [:])
        batch.plaintextAllowedRooms = [roomId]
        return batch
    }

    func updateChannelSecurity(organisationId: String, channelId: String, isConfidential: Bool?) async {}

    func backfillRoomMessages(roomId: String, fromToken: String, limit: Int)
        async throws(MatrixClientFailure) -> [MatrixRawTimelineEvent] { [] }

    func sendMessage(roomId: String, transactionId: String, body: String, replyToEventId: String?,
                     attachments: [AttachmentMetadataRef]) async throws(MatrixClientFailure) -> String { "$sent" }

    func editMessage(roomId: String, transactionId: String, targetEventId: String, newBody: String)
        async throws(MatrixClientFailure) -> String { "$edit" }

    func redactEvent(roomId: String, transactionId: String, targetEventId: String)
        async throws(MatrixClientFailure) -> String { "$redact" }

    func sendReaction(roomId: String, transactionId: String, targetEventId: String, emojiKey: String)
        async throws(MatrixClientFailure) -> String { "$react" }

    func uploadAttachment(organisationId: String, channelId: String, payload: AttachmentUploadPayload)
        async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        throw .serviceUnavailable
    }
}
