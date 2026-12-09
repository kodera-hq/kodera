import Foundation
import SwiftUI
import XCTest
import KoderaDomain
@testable import Kodera
@testable import KoderaClient

/// A first channel load can be waiting on the member in the sign-in sheet. Leaving the foreground must not cancel
/// it, a load that fails must say so instead of showing an empty channel, and a lost connection must neither
/// hide the messages nor reopen the sign-in sheet on its own.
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
        XCTAssertNil(model.channelStatusKey, "a live channel shows no status line")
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
        // Coming back to the app is one of the moments where signing in again may be offered.
        let prompts = await transport.syncPrompts
        XCTAssertEqual(prompts.last, true)
    }

    func testFailedFirstLoadShowsAnErrorWithRetryNotAnEmptyChannel() async throws {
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
        XCTAssertNil(model.channelStatusKey, "the timeline carries the failure; no second status line")
        model.composerText = "Bonjour"
        XCTAssertFalse(model.isComposerAvailable)
        XCTAssertFalse(model.canSend)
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

    func testMissingConversationServiceShowsAnErrorNotAnEmptyChannel() async throws {
        let model = ChannelConversationModel(scope: try scope())
        defer { model.clear() }
        model.startSyncLoop()
        let failed = await waitUntil { model.loadFailed }
        XCTAssertTrue(failed)
        XCTAssertEqual(model.timelinePlaceholder, .failed)
        model.composerText = "Bonjour"
        XCTAssertFalse(model.isComposerAvailable)
        XCTAssertFalse(model.canSend, "nothing may be queued that can never be sent")
        let stopped = await waitUntil { !model.isSyncLoopRunning }
        XCTAssertTrue(stopped)
    }

    func testLoadedChannelWithoutMessagesIsEmpty() async throws {
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        await transport.emptyRoom()
        let model = ChannelConversationModel(scope: try scope(), transport: transport)
        defer { model.clear() }
        model.startSyncLoop()
        let loaded = await waitUntil { model.hasLoaded }
        XCTAssertTrue(loaded)
        XCTAssertEqual(model.timelinePlaceholder, .empty)
    }

    func testLostConnectionKeepsMessagesBacksOffAndPollsNeverPromptSignIn() async throws {
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let model = fastPollingModel(try scope(), transport)
        defer { model.clear() }
        model.startSyncLoop()
        let loaded = await waitUntil { !model.messages.isEmpty }
        XCTAssertTrue(loaded)

        // The session expired and cannot be renewed silently: every poll fails.
        await transport.failSync(.unauthorized)
        let lost = await waitUntil { model.connectionLost }
        XCTAssertTrue(lost)
        XCTAssertEqual(model.channelStatusKey, "conversation.status_connection_lost")
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue"], "messages stay visible")
        XCTAssertNil(model.timelinePlaceholder, "never the empty state, never the first-load error")
        XCTAssertFalse(model.loadFailed)

        let retried = await waitUntil { await transport.syncCalls >= 4 }
        XCTAssertTrue(retried, "polling stopped instead of retrying")
        XCTAssertTrue(model.isSyncLoopRunning)
        XCTAssertGreaterThan(model.nextPollDelay, model.pollIntervalNanoseconds, "failed updates must back off")
        XCTAssertLessThanOrEqual(model.nextPollDelay, model.maxPollIntervalNanoseconds)
        let prompts = await transport.syncPrompts
        XCTAssertFalse(prompts.contains(true), "a poll opened the sign-in sheet: \(prompts)")
        let loads = await transport.bootstrapCalls
        XCTAssertEqual(loads, 1, "a lost connection must not reload the channel from scratch")

        await transport.failSync(nil)
        let recovered = await waitUntil { !model.connectionLost }
        XCTAssertTrue(recovered)
        XCTAssertNil(model.channelStatusKey, "the status line disappears on recovery")
        XCTAssertEqual(model.nextPollDelay, model.pollIntervalNanoseconds)
    }

    func testLostConnectionOnAnEmptyChannelIsNotShownAsEmpty() async throws {
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        await transport.emptyRoom()
        let model = fastPollingModel(try scope(), transport)
        defer { model.clear() }
        model.startSyncLoop()
        let loaded = await waitUntil { model.timelinePlaceholder == .empty }
        XCTAssertTrue(loaded)
        await transport.failSync(.serviceUnavailable)
        let lost = await waitUntil { model.connectionLost }
        XCTAssertTrue(lost)
        XCTAssertNil(model.timelinePlaceholder)
        XCTAssertEqual(model.channelStatusKey, "conversation.status_connection_lost")
    }

    func testExplicitTryAgainMayOfferSignInWhilePollsDoNot() async throws {
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let model = fastPollingModel(try scope(), transport)
        defer { model.clear() }
        model.startSyncLoop()
        _ = await waitUntil { !model.messages.isEmpty }
        await transport.failSync(.unauthorized)
        _ = await waitUntil { model.connectionLost }
        // The member taps the header refresh between two polls.
        var before = 0
        var tapped = false
        for _ in 0..<500 where !tapped {
            before = await transport.syncPrompts.count
            if !model.isSyncing {
                model.reload()
                tapped = true
            } else {
                try? await Task.sleep(nanoseconds: 1_000_000)
            }
        }
        XCTAssertTrue(tapped)
        let asked = await waitUntil { await transport.syncPrompts.count > before }
        XCTAssertTrue(asked)
        let prompts = await transport.syncPrompts
        XCTAssertTrue(prompts[before...].contains(true), "the member's own tap may open the sign-in sheet")
        XCTAssertTrue(model.isSyncLoopRunning, "only one loop keeps polling after the tap")
    }

    func testNoSecondLoadWhileTheFirstIsPendingOrInFlight() async throws {
        let transport = GatedConversationTransport()
        let model = ChannelConversationModel(scope: try scope(), transport: transport)
        defer { model.clear() }
        model.startSyncLoop()
        // Tapped before the loop task even ran.
        model.reload()
        let entered = await waitUntil { await transport.bootstrapCalls == 1 }
        XCTAssertTrue(entered)
        // Tapped, pushed and called again while the first load waits on the sign-in sheet.
        model.reload()
        let again = await model.bootstrap()
        XCTAssertFalse(again)
        let refreshed = await model.refreshSync(allowsSignInPrompt: true)
        XCTAssertFalse(refreshed)
        try? await Task.sleep(nanoseconds: 50_000_000)
        let loads = await transport.bootstrapCalls
        XCTAssertEqual(loads, 1, "a second sign-in would collide with the open one")
        XCTAssertFalse(model.loadFailed, "no false failure behind the open sign-in sheet")

        await transport.releaseBootstrap()
        let loaded = await waitUntil { !model.messages.isEmpty }
        XCTAssertTrue(loaded)
        let finalLoads = await transport.bootstrapCalls
        XCTAssertEqual(finalLoads, 1)
    }

    func testLoopCancelledBeforeItRanNeitherLoadsNorDropsTheDeferredStop() async throws {
        let transport = GatedConversationTransport()
        let model = ChannelConversationModel(scope: try scope(), transport: transport)
        defer { model.clear() }
        // Start, leave and come back before any loop task has run.
        model.startSyncLoop()
        model.setForeground(false)
        model.setForeground(true)
        let entered = await waitUntil { await transport.bootstrapCalls == 1 }
        XCTAssertTrue(entered)
        try? await Task.sleep(nanoseconds: 50_000_000)
        let loads = await transport.bootstrapCalls
        XCTAssertEqual(loads, 1, "the cancelled loop started a load of its own")

        // Leaving during the replacement's first load still defers the stop instead of cancelling the sign-in.
        model.setForeground(false)
        XCTAssertTrue(model.isSyncLoopRunning)
        await transport.releaseBootstrap()
        let finished = await waitUntil { await transport.bootstrapsFinished == 1 }
        XCTAssertTrue(finished)
        let cancelled = await transport.bootstrapSawCancellation
        XCTAssertFalse(cancelled)
        let stopped = await waitUntil { !model.isSyncLoopRunning }
        XCTAssertTrue(stopped)
    }

    func testPollBackfillNeverOpensSignInAndShowsTheLostConnection() async throws {
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        // Every poll reports a gap, and filling it hits an expired session whose silent renewal is refused.
        await transport.limitSyncs()
        await transport.expireSessionForBackfill()
        let model = fastPollingModel(try scope(), transport)
        defer { model.clear() }
        model.startSyncLoop()

        let lost = await waitUntil { model.connectionLost }
        XCTAssertTrue(lost, "a refused renewal during a poll must show the lost connection")
        let backfills = await transport.backfillPrompts
        XCTAssertFalse(backfills.isEmpty, "the poll never filled its gap")
        XCTAssertFalse(backfills.contains(true), "a poll's backfill was allowed to open the sign-in sheet")
        let prompts = await transport.signInPrompts
        XCTAssertEqual(prompts, 0, "a poll opened the sign-in sheet")
        XCTAssertEqual(model.channelStatusKey, "conversation.status_connection_lost")
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue"], "the messages stay visible")
        XCTAssertNil(model.timelinePlaceholder)
        XCTAssertTrue(model.isSyncLoopRunning, "polling carries on with a growing pause")
    }

    func testSendFailureStaysOnTheMessageRow() async throws {
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let model = ChannelConversationModel(scope: try scope(), transport: transport)
        defer { model.clear() }
        await model.bootstrap()
        await transport.failSends(true)
        model.composerText = "Bonjour"
        await model.sendComposerMessage()
        XCTAssertEqual(model.messages.last?.deliveryStatus, .failed)
        XCTAssertNil(model.channelStatusKey, "a failed send is not a channel problem")
        XCTAssertFalse(model.connectionLost)
        XCTAssertTrue(model.isComposerAvailable)
    }

    func testFailedSendRetryIsDisabledWhileTheConnectionIsLost() async throws {
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let model = ChannelConversationModel(scope: try scope(), transport: transport)
        defer { model.clear() }
        await model.bootstrap()
        await transport.failSends(true)
        model.composerText = "Bonjour"
        await model.sendComposerMessage()
        let txnId = try XCTUnwrap(model.messages.last?.transactionId)
        XCTAssertTrue(model.canRetrySend)

        // A later update fails: the status line says so, and "Tap to retry" is disabled instead of doing nothing.
        await transport.failSync(.serviceUnavailable)
        await model.refreshSync()
        XCTAssertEqual(model.channelStatusKey, "conversation.status_connection_lost")
        XCTAssertFalse(model.canRetrySend)

        await transport.failSync(nil)
        await transport.failSends(false)
        await model.refreshSync()
        XCTAssertNil(model.channelStatusKey)
        XCTAssertTrue(model.canRetrySend)
        await model.retryFailedMessage(transactionId: txnId)
        XCTAssertEqual(model.messages.last?.deliveryStatus, .sent)
    }

    /// After "Try again", VoiceOver focus moves to each state that replaces the button, so a spinner that turns
    /// into a failure or an empty channel is a real focus move; without a retry only a failure is announced.
    func testTimelineAccessibilityFollowsEachStateAfterTryAgain() {
        typealias Update = ChannelConversationView.TimelineAccessibilityUpdate
        let update = ChannelConversationView.timelineAccessibilityUpdate
        XCTAssertEqual(update(.loading, true), Update(focus: .loading, announcesFailure: false, retryStillPending: true))
        XCTAssertEqual(update(.failed, true), Update(focus: .failed, announcesFailure: false, retryStillPending: false))
        XCTAssertEqual(update(.empty, true), Update(focus: .empty, announcesFailure: false, retryStillPending: false))
        XCTAssertEqual(update(nil, true), Update(focus: nil, announcesFailure: false, retryStillPending: false))
        XCTAssertEqual(update(.loading, false), Update(focus: nil, announcesFailure: false, retryStillPending: false))
        XCTAssertEqual(update(.failed, false), Update(focus: nil, announcesFailure: true, retryStillPending: false))
        XCTAssertEqual(update(.empty, false), Update(focus: nil, announcesFailure: false, retryStillPending: false))
        XCTAssertNotEqual(update(.loading, true).focus, update(.failed, true).focus)
        XCTAssertNotEqual(update(.loading, true).focus, update(.empty, true).focus)
    }

    /// The shared conversation-state copy (the same table drives the Android client).
    func testConversationStateCopyMatchesTheSharedTable() throws {
        let table: [String: [String: String]] = [
            "conversation.status_connecting": ["fr": "Chargement des messages…", "en": "Loading messages…"],
            "conversation.load_failed": ["fr": "Impossible de charger les messages.", "en": "Couldn’t load messages."],
            "conversation.load_retry": ["fr": "Réessayer", "en": "Try again"],
            "conversation.status_connection_lost": ["fr": "Connexion perdue. Nouvel essai en cours…",
                                                    "en": "Connection lost. Retrying…"],
            "conversation.empty_timeline": ["fr": "Aucun message dans ce salon pour l’instant.",
                                            "en": "No messages in this channel yet."],
            "conversation.delivery_failed": ["fr": "Échec de l’envoi. Touchez pour réessayer.",
                                             "en": "Not sent. Tap to retry."],
        ]
        let shown = Array(table.keys) + ["conversation.status_secure_transport_required", "conversation.sync_refresh"]
        for language in ["fr", "en"] {
            let path = try XCTUnwrap(Bundle.main.path(forResource: language, ofType: "lproj"), language)
            let bundle = try XCTUnwrap(Bundle(path: path))
            for (key, values) in table {
                XCTAssertEqual(bundle.localizedString(forKey: key, value: nil, table: nil), values[language], "\(language) \(key)")
            }
            for key in shown {
                let value = bundle.localizedString(forKey: key, value: nil, table: nil)
                XCTAssertNotEqual(value, key, "\(language) lacks \(key)")
                for jargon in ["Matrix", "sync", "Sync", "room", "Room", "queued", "file locale"] {
                    XCTAssertFalse(value.contains(jargon), "\(language) \(key): \(value)")
                }
            }
        }
    }

    // MARK: Helpers

    private func fastPollingModel(_ scope: ChannelConversationScope,
                                  _ transport: GatedConversationTransport) -> ChannelConversationModel {
        let model = ChannelConversationModel(scope: scope, transport: transport)
        model.pollIntervalNanoseconds = 10_000_000
        model.maxPollIntervalNanoseconds = 80_000_000
        return model
    }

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
actor GatedConversationTransport: ChannelConversationTransport {
    nonisolated let ownUserId = "@member:community.kodera.test"
    private let roomId = "!general:community.kodera.test"
    private(set) var bootstrapCalls = 0
    private(set) var bootstrapsFinished = 0
    private(set) var bootstrapSawCancellation = false
    private(set) var syncCalls = 0
    /// Whether each live update was allowed to open the sign-in sheet.
    private(set) var syncPrompts: [Bool] = []
    private var syncFailure: MatrixClientFailure?
    private var sendsFail = false
    private var releasedBootstraps = 0
    private var holdsBootstrap = true
    private var bootstrapFailure: MatrixClientFailure?
    private var welcomeMessages = true
    private var limitsSyncs = false
    private var backfillSessionExpired = false
    /// Whether each backfill was allowed to open the sign-in sheet.
    private(set) var backfillPrompts: [Bool] = []
    /// Sign-in sheets opened to fill a gap.
    private(set) var signInPrompts = 0

    func releaseBootstrap() { releasedBootstraps += 1 }
    func stopHolding() { holdsBootstrap = false }
    func failBootstrap(_ failure: MatrixClientFailure?) { bootstrapFailure = failure }
    func emptyRoom() { welcomeMessages = false }
    func failSync(_ failure: MatrixClientFailure?) { syncFailure = failure }
    func failSends(_ fail: Bool) { sendsFail = fail }
    func limitSyncs() { limitsSyncs = true }
    func expireSessionForBackfill() { backfillSessionExpired = true }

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
        try await syncRoom(roomId: roomId, since: since, allowsSignInPrompt: true)
    }

    func syncRoom(roomId: String, since: String?, allowsSignInPrompt: Bool) async throws(MatrixClientFailure) -> MatrixSyncBatch {
        syncCalls += 1
        syncPrompts.append(allowsSignInPrompt)
        if let syncFailure { throw syncFailure }
        // With `limitSyncs()`, too many new messages: the update asks for the gap to be filled with a backfill.
        var batch = limitsSyncs
            ? MatrixSyncBatch(nextBatch: "s\(syncCalls + 1)",
                              roomDeltas: [roomId: MatrixRoomSyncDelta(events: [], limited: true, prevBatch: "gap\(syncCalls)")])
            : MatrixSyncBatch(nextBatch: "s\(syncCalls + 1)", roomEvents: [:])
        batch.plaintextAllowedRooms = [roomId]
        return batch
    }

    func updateChannelSecurity(organisationId: String, channelId: String, isConfidential: Bool?) async {}

    /// Like the production transport, the three-argument backfill may open the sign-in sheet.
    func backfillRoomMessages(roomId: String, fromToken: String, limit: Int)
        async throws(MatrixClientFailure) -> [MatrixRawTimelineEvent] {
        try await backfillRoomMessages(roomId: roomId, fromToken: fromToken, limit: limit, allowsSignInPrompt: true)
    }

    func backfillRoomMessages(roomId: String, fromToken: String, limit: Int, allowsSignInPrompt: Bool)
        async throws(MatrixClientFailure) -> [MatrixRawTimelineEvent] {
        backfillPrompts.append(allowsSignInPrompt)
        if backfillSessionExpired {
            // 401, then the silent renewal is refused: only the sign-in sheet could recover the session.
            guard allowsSignInPrompt else { throw .unauthorized }
            signInPrompts += 1
        }
        return []
    }

    func sendMessage(roomId: String, transactionId: String, body: String, replyToEventId: String?,
                     attachments: [AttachmentMetadataRef]) async throws(MatrixClientFailure) -> String {
        if sendsFail { throw .serviceUnavailable }
        return "$sent"
    }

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
