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
    private static let generalId = "22222222-2222-4222-8222-222222222222"
    private static let otherChannelId = "33333333-3333-4333-8333-333333333333"
    private static let otherOrgId = "44444444-4444-4444-8444-444444444444"

    func testOnlyBackgroundTakesTheSceneOutOfTheForeground() {
        XCTAssertTrue(AppSessionModel.sceneActivity(for: .active) == (visible: true, interactive: true))
        // A system alert, the sign-in sheet or Control Center: still visible, not interactive.
        XCTAssertTrue(AppSessionModel.sceneActivity(for: .inactive) == (visible: true, interactive: false))
        XCTAssertTrue(AppSessionModel.sceneActivity(for: .background) == (visible: false, interactive: false))
    }

    func testInactiveSceneDuringFirstLoadKeepsTheLoadAndTheLoop() async throws {
        let transport = GatedConversationTransport()
        let model = ChannelConversationModel(scope: try scope(), transport: transport)
        closeAtTearDown(model, transport)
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
        closeAtTearDown(model, transport)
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
        closeAtTearDown(model, transport)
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
        closeAtTearDown(model, transport)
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
        closeAtTearDown(model, transport)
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
        closeAtTearDown(model)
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
        closeAtTearDown(model, transport)
        model.startSyncLoop()
        let loaded = await waitUntil { model.hasLoaded }
        XCTAssertTrue(loaded)
        XCTAssertEqual(model.timelinePlaceholder, .empty)
    }

    func testLostConnectionKeepsMessagesBacksOffAndPollsNeverPromptSignIn() async throws {
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let model = fastPollingModel(try scope(), transport)
        closeAtTearDown(model, transport)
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
        closeAtTearDown(model, transport)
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
        closeAtTearDown(model, transport)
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
        closeAtTearDown(model, transport)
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
        closeAtTearDown(model, transport)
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
        closeAtTearDown(model, transport)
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
        closeAtTearDown(model, transport)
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
        closeAtTearDown(model, transport)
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
            "conversation.status_secure_transport_required": ["fr": "L’envoi n’est pas encore possible ici sur mobile.",
                                                              "en": "You can’t send messages here on mobile yet."],
        ]
        let shown = Array(table.keys) + ["conversation.sync_refresh"]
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

    // MARK: Failed sends (p0-conv)

    /// A channel of the given store, whose announcements are recorded instead of spoken. It is closed, and its tasks
    /// joined, when the test ends.
    private func failedSendModel(_ store: FailedSendStore, _ transport: GatedConversationTransport,
                                 scope: ChannelConversationScope? = nil,
                                 announced: AnnouncementLog = AnnouncementLog()) throws -> ChannelConversationModel {
        let model = ChannelConversationModel(scope: try scope ?? self.scope(), transport: transport, failedSends: store,
                                             announce: { announced.keys.append($0) })
        closeAtTearDown(model, transport)
        return model
    }

    /// Loads a channel and fails one send in it; returns the failed message.
    @discardableResult
    private func failOneSend(_ model: ChannelConversationModel, _ transport: GatedConversationTransport,
                             body: String) async throws -> MatrixTimelineMessage {
        if !model.hasLoaded { await model.bootstrap() }
        await transport.failSends(true)
        model.composerText = body
        await model.sendComposerMessage()
        let failed = try XCTUnwrap(model.messages.last)
        XCTAssertEqual(failed.deliveryStatus, .failed)
        XCTAssertEqual(failed.body, body)
        return failed
    }

    /// Criterion 1: leave the channel and open it again: the message is there, "Not sent", with Try again and
    /// Delete, in the order written, with its reply target and attachments.
    func testFailedSendComesBackAfterLeavingAndReopeningTheChannel() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let first = try failedSendModel(store, transport)
        await first.bootstrap()
        first.selectReplyTarget(try XCTUnwrap(first.messages.first))
        let reply = try await failOneSend(first, transport, body: "Bonjour")
        first.composerText = "Avec une photo"
        first.stageAttachment(try AttachmentUploadPayload(filename: "photo.png", contentType: .png, data: Data([1, 2, 3])))
        await first.sendComposerMessage()
        let withPhoto = try XCTUnwrap(first.messages.last)
        XCTAssertEqual(withPhoto.deliveryStatus, .failed, "the upload fails, so the send fails")
        first.clear()
        XCTAssertEqual(store.count, 2, "closing the channel only detaches")

        let reopened = try failedSendModel(store, transport)
        // Shown at once, before the channel has loaded, so Delete works while it loads.
        XCTAssertEqual(reopened.messages.map(\.body), ["Bonjour", "Avec une photo"])
        XCTAssertEqual(reopened.messages.map(\.deliveryStatus), [.failed, .failed])
        await reopened.bootstrap()
        XCTAssertEqual(reopened.messages.map(\.body), ["Bienvenue", "Bonjour", "Avec une photo"])
        XCTAssertEqual(reopened.messages.map(\.deliveryStatus), [.sent, .failed, .failed])
        XCTAssertEqual(reopened.messages[1].transactionId, reply.transactionId)
        XCTAssertEqual(reopened.messages[1].key, reply.key)
        XCTAssertEqual(reopened.messages[1].replyToEventId, "$welcome")
        XCTAssertEqual(reopened.messages[1].replyPreview?.bodyExcerpt, "Bienvenue")
        XCTAssertEqual(reopened.messages[2].attachments.map(\.filename), ["photo.png"])
        XCTAssertEqual(reopened.messages[2].attachments, withPhoto.attachments)
        XCTAssertEqual(reopened.messages[1].sender, transport.ownUserId)
        XCTAssertTrue(reopened.canRetrySend)
        XCTAssertTrue(reopened.canDeleteFailedSend)
        XCTAssertNil(reopened.failedSendHint, "Try again works: no hint")
        XCTAssertEqual(ConversationMessageRow.failedRowAccessibility(canRetry: reopened.canRetrySend,
                                                                     hint: reopened.failedSendHint),
                       .init(valueKeys: ["conversation.failed.status"],
                             actionKeys: ["conversation.failed.retry", "conversation.failed.delete"]))
    }

    /// Criterion 2: the same after opening another channel in between (and in another organisation), and after a
    /// background and foreground cycle.
    func testFailedSendSurvivesAnotherChannelAndTheBackground() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let first = try failedSendModel(store, transport)
        try await failOneSend(first, transport, body: "Pas encore parti")
        first.clear()

        // Another channel, and the same channel id in another organisation, never show it.
        for other in [try scope(channelId: Self.otherChannelId), try scope(organisationId: Self.otherOrgId)] {
            let model = try failedSendModel(store, transport, scope: other)
            XCTAssertTrue(model.messages.isEmpty)
            await model.bootstrap()
            XCTAssertEqual(model.messages.map(\.body), ["Bienvenue"])
            model.clear()
        }
        XCTAssertEqual(store.count, 1)

        let back = try failedSendModel(store, transport)
        await back.bootstrap()
        XCTAssertEqual(back.messages.map(\.body), ["Bienvenue", "Pas encore parti"])
        back.setForeground(false)
        XCTAssertEqual(back.messages.last?.deliveryStatus, .failed)
        XCTAssertFalse(back.canRetrySend)
        XCTAssertNil(back.failedSendHint, "nothing is said in the background")
        back.setForeground(true)
        back.stopSyncLoop()
        XCTAssertEqual(back.messages.map(\.body), ["Bienvenue", "Pas encore parti"])
        XCTAssertEqual(back.messages.last?.deliveryStatus, .failed)
        XCTAssertTrue(back.canRetrySend)
        XCTAssertEqual(store.count, 1)
    }

    /// Criterion 3: Try again while connected sends it with its first transaction id; the row becomes a sent
    /// message and the store no longer holds it.
    func testTryAgainAfterReopeningSendsItAndEmptiesTheStore() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let first = try failedSendModel(store, transport)
        let failed = try await failOneSend(first, transport, body: "Envoie-moi")
        first.clear()

        let reopened = try failedSendModel(store, transport)
        await reopened.bootstrap()
        await transport.failSends(false)
        await reopened.retryFailedMessage(transactionId: try XCTUnwrap(failed.transactionId))
        XCTAssertEqual(reopened.messages.last?.deliveryStatus, .sent)
        XCTAssertEqual(reopened.messages.last?.key, failed.key)
        let attempts = await transport.sendTransactions
        XCTAssertEqual(attempts, [failed.transactionId, failed.transactionId], "Try again reuses the transaction id")
        XCTAssertEqual(store.count, 0)
        reopened.clear()

        let again = try failedSendModel(store, transport)
        XCTAssertTrue(again.messages.isEmpty)
    }

    /// Criterion 4: Delete removes it from the timeline and the store at once, and the announcement fires.
    func testDeleteRemovesTheFailedMessageEverywhereAndAnnouncesIt() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let announced = AnnouncementLog()
        let model = try failedSendModel(store, transport, announced: announced)
        let failed = try await failOneSend(model, transport, body: "À supprimer")
        let txnId = try XCTUnwrap(failed.transactionId)

        // A sent message is never deleted this way.
        let welcomeTxn = model.messages.first?.transactionId
        model.deleteFailedMessage(transactionId: welcomeTxn ?? "$welcome")
        XCTAssertEqual(model.messages.count, 2)
        XCTAssertTrue(announced.keys.isEmpty)

        model.deleteFailedMessage(transactionId: txnId)
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue"])
        XCTAssertEqual(store.count, 0)
        XCTAssertEqual(announced.keys, ["conversation.failed.deleted"])
        await model.retryFailedMessage(transactionId: txnId)
        let attempts = await transport.sendTransactions
        XCTAssertEqual(attempts, [txnId], "a deleted message is never sent")
        model.clear()

        let reopened = try failedSendModel(store, transport)
        await reopened.bootstrap()
        XCTAssertEqual(reopened.messages.map(\.body), ["Bienvenue"])
    }

    /// Criterion 6, connection lost: reached through a real failed update. Try again is disabled, the offline hint
    /// shows, Delete works.
    func testLostConnectionDisablesTryAgainShowsTheOfflineHintAndKeepsDelete() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let announced = AnnouncementLog()
        let model = try failedSendModel(store, transport, announced: announced)
        let failed = try await failOneSend(model, transport, body: "Hors ligne")
        await transport.failSync(.serviceUnavailable)
        await model.refreshSync()
        XCTAssertEqual(model.channelStatusKey, "conversation.status_connection_lost")
        XCTAssertFalse(model.canRetrySend)
        XCTAssertEqual(model.failedSendHint, .offline)
        XCTAssertEqual(model.failedSendHint?.key, "conversation.failed.offline_hint")
        XCTAssertEqual(ConversationMessageRow.failedRowAccessibility(canRetry: model.canRetrySend, hint: model.failedSendHint),
                       .init(valueKeys: ["conversation.failed.status", "conversation.failed.offline_hint"],
                             actionKeys: ["conversation.failed.delete"]))
        let txnId = try XCTUnwrap(failed.transactionId)
        await model.retryFailedMessage(transactionId: txnId)
        let attempts = await transport.sendTransactions
        XCTAssertEqual(attempts.count, 1, "a disabled Try again sends nothing")
        XCTAssertTrue(model.canDeleteFailedSend)
        model.deleteFailedMessage(transactionId: txnId)
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue"])
        XCTAssertEqual(store.count, 0)
        XCTAssertEqual(announced.keys, ["conversation.failed.deleted"])
    }

    /// Criterion 6, confidential: a channel that became confidential, whose confidentiality is unknown, or that a
    /// reopened load reports as confidential. Try again is disabled, the blocked hint shows, Delete works.
    func testConfidentialChannelDisablesTryAgainShowsTheBlockedHintAndKeepsDelete() async throws {
        for becomes in [true, nil] as [Bool?] {
            let store = FailedSendStore()
            let transport = GatedConversationTransport()
            await transport.stopHolding()
            let announced = AnnouncementLog()
            let model = try failedSendModel(store, transport, announced: announced)
            let failed = try await failOneSend(model, transport, body: "Confidentiel")
            model.updateChannelSecurity(isConfidential: becomes)
            XCTAssertEqual(model.channelStatusKey, "conversation.status_secure_transport_required")
            XCTAssertFalse(model.canRetrySend)
            XCTAssertEqual(model.failedSendHint, .blocked)
            XCTAssertEqual(model.failedSendHint?.key, "conversation.failed.blocked_hint")
            let txnId = try XCTUnwrap(failed.transactionId)
            await model.retryFailedMessage(transactionId: txnId)
            let attempts = await transport.sendTransactions
            XCTAssertEqual(attempts.count, 1, "a confidential channel never receives it")
            model.clear()

            // Reopened, the channel now reports itself confidential: still blocked, still deletable.
            let reopened = try failedSendModel(store, transport, scope: try scope(isConfidential: becomes),
                                               announced: announced)
            await reopened.bootstrap()
            XCTAssertEqual(reopened.channelStatusKey, "conversation.status_secure_transport_required")
            XCTAssertEqual(reopened.failedSendHint, .blocked)
            XCTAssertEqual(reopened.messages.last?.deliveryStatus, .failed)
            reopened.deleteFailedMessage(transactionId: txnId)
            XCTAssertEqual(reopened.messages.map(\.body), ["Bienvenue"])
            XCTAssertEqual(store.count, 0)
            XCTAssertEqual(announced.keys, ["conversation.failed.deleted"])
            reopened.clear()
        }
    }

    /// Criterion 6, still loading: the reopened channel has no status yet. Try again is disabled and no hint is
    /// shown; Delete works.
    func testWhileTheReopenedChannelLoadsTryAgainIsDisabledWithoutAHintAndDeleteWorks() async throws {
        let store = FailedSendStore()
        let earlier = GatedConversationTransport()
        await earlier.stopHolding()
        let first = try failedSendModel(store, earlier)
        let failed = try await failOneSend(first, earlier, body: "Pendant le chargement")
        first.clear()

        let transport = GatedConversationTransport() // holds the first load, like a sign-in sheet
        let announced = AnnouncementLog()
        let reopened = try failedSendModel(store, transport, announced: announced)
        reopened.startSyncLoop()
        let entered = await waitUntil { await transport.bootstrapCalls == 1 }
        XCTAssertTrue(entered)
        XCTAssertEqual(reopened.timelinePlaceholder, .loading)
        XCTAssertNil(reopened.channelStatusKey)
        XCTAssertEqual(reopened.messages.map(\.body), ["Pendant le chargement"])
        XCTAssertFalse(reopened.canRetrySend)
        XCTAssertNil(reopened.failedSendHint, "loading is not a reason to show a hint")
        let txnId = try XCTUnwrap(failed.transactionId)
        await reopened.retryFailedMessage(transactionId: txnId)
        let attempts = await transport.sendTransactions
        XCTAssertTrue(attempts.isEmpty)
        reopened.deleteFailedMessage(transactionId: txnId)
        XCTAssertTrue(reopened.messages.isEmpty)
        XCTAssertEqual(store.count, 0)
        XCTAssertEqual(announced.keys, ["conversation.failed.deleted"])

        await transport.releaseBootstrap()
        let loaded = await waitUntil { reopened.hasLoaded }
        XCTAssertTrue(loaded)
        XCTAssertEqual(reopened.messages.map(\.body), ["Bienvenue"], "a deleted message never comes back")
    }

    /// A send still on its way when the channel closes is not dropped: it comes back as failed, and Try again
    /// reuses its transaction id.
    func testASendStillOnItsWayWhenTheChannelClosesComesBackAsFailed() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        await transport.holdSends(true)
        let model = try failedSendModel(store, transport)
        await model.bootstrap()
        model.composerText = "En route"
        model.launchFencedTask { await model.sendComposerMessage() }
        let sending = await waitUntil { await transport.sendTransactions.count == 1 }
        XCTAssertTrue(sending)
        XCTAssertEqual(model.messages.last?.deliveryStatus, .sending)
        let txnId = try XCTUnwrap(model.messages.last?.transactionId)
        model.clear()
        XCTAssertEqual(store.count, 1)

        await transport.releaseSends()
        let reopened = try failedSendModel(store, transport)
        await reopened.bootstrap()
        XCTAssertEqual(reopened.messages.map(\.body), ["Bienvenue", "En route"])
        XCTAssertEqual(reopened.messages.last?.deliveryStatus, .failed)
        await reopened.retryFailedMessage(transactionId: txnId)
        XCTAssertEqual(reopened.messages.last?.deliveryStatus, .sent)
        let attempts = await transport.sendTransactions
        XCTAssertEqual(attempts, [txnId, txnId])
        XCTAssertEqual(store.count, 0)
    }

    /// A failed send the server did receive (its transaction id comes back in the load) is shown as sent and
    /// leaves the store: it is never offered twice.
    func testAFailedSendTheServerHoldsIsShownSentAfterReopening() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let first = try failedSendModel(store, transport)
        let failed = try await failOneSend(first, transport, body: "Arrivé quand même")
        first.clear()
        await transport.addBootstrapEvents([MatrixRawTimelineEvent(
            type: "m.room.message", eventId: "$arrived", sender: transport.ownUserId,
            originServerTs: 1_700_000_000_500, msgtype: "m.text", body: "Arrivé quand même",
            transactionId: failed.transactionId
        )])

        let reopened = try failedSendModel(store, transport)
        XCTAssertEqual(reopened.messages.map(\.deliveryStatus), [.failed])
        await reopened.bootstrap()
        XCTAssertEqual(reopened.messages.map(\.body), ["Bienvenue", "Arrivé quand même"])
        XCTAssertEqual(reopened.messages.map(\.deliveryStatus), [.sent, .sent])
        XCTAssertEqual(store.count, 0)
    }

    // MARK: Failed sends, round 2 (sent never shown as failed, room and account, order, accessibility)

    /// A message of the channel, from another member unless said otherwise.
    private func roomMessage(_ eventId: String, _ body: String, sender: String = "@guide:community.kodera.test",
                             at offset: Int64 = 0, transactionId: String? = nil) -> MatrixRawTimelineEvent {
        MatrixRawTimelineEvent(type: "m.room.message", eventId: eventId, sender: sender,
                               originServerTs: 1_700_000_001_000 + offset, msgtype: "m.text", body: body,
                               transactionId: transactionId)
    }

    /// R3: the server accepts a send after the channel closed (its answer was on its way). Closing kept the send as
    /// failed; the answer takes it out of the session's store even though that conversation is closed.
    func testASendTheServerAcceptsAfterTheChannelClosedLeavesTheStore() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        await transport.holdSends(true)
        await transport.answerHeldSendsEvenIfCancelled()
        let model = try failedSendModel(store, transport)
        await model.bootstrap()
        model.composerText = "Parti juste à temps"
        model.launchFencedTask { await model.sendComposerMessage() }
        let sending = await waitUntil { await transport.sendTransactions.count == 1 }
        XCTAssertTrue(sending)
        model.clear()
        XCTAssertEqual(store.count, 1, "its outcome is not known when the channel closes")

        await transport.releaseSends()
        let settled = await waitUntil { store.count == 0 }
        XCTAssertTrue(settled, "the server accepted it: it is no longer kept as failed")
        let reopened = try failedSendModel(store, transport)
        XCTAssertTrue(reopened.messages.isEmpty, "never offered again as not sent")
    }

    /// R3: the server accepts a send after the channel closed, while the channel was already reopened and loaded
    /// without its echo. The reopened channel shows it as sent at once, with neither Try again nor Delete, and a
    /// later live update never brings "Not sent" back.
    func testASendTheServerAcceptsAfterTheChannelClosedIsShownSentInTheReopenedChannel() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        await transport.holdSends(true)
        await transport.answerHeldSendsEvenIfCancelled()
        let announced = AnnouncementLog()
        let model = try failedSendModel(store, transport)
        await model.bootstrap()
        model.composerText = "Parti juste à temps"
        model.launchFencedTask { await model.sendComposerMessage() }
        let sending = await waitUntil { await transport.sendTransactions.count == 1 }
        XCTAssertTrue(sending)
        let txnId = try XCTUnwrap(model.messages.last?.transactionId)
        let key = try XCTUnwrap(model.messages.last?.key)
        model.clear()

        let reopened = try failedSendModel(store, transport, announced: announced)
        await reopened.bootstrap()
        XCTAssertEqual(reopened.messages.map(\.body), ["Bienvenue", "Parti juste à temps"])
        XCTAssertEqual(reopened.messages.last?.deliveryStatus, .failed, "its outcome is not known yet")

        await transport.releaseSends()
        await model.waitUntilIdle()
        XCTAssertEqual(store.count, 0)
        XCTAssertEqual(reopened.messages.map(\.body), ["Bienvenue", "Parti juste à temps"])
        XCTAssertEqual(reopened.messages.map(\.deliveryStatus), [.sent, .sent], "the server has it: never Not sent")
        XCTAssertEqual(reopened.messages.last?.key, key)
        XCTAssertEqual(reopened.messages.last?.eventId, "$sent-\(txnId)")
        XCTAssertFalse(reopened.canRetrySend(transactionId: txnId))
        reopened.deleteFailedMessage(transactionId: txnId)
        XCTAssertEqual(reopened.messages.count, 2, "a sent message is never deleted this way")
        XCTAssertTrue(announced.keys.isEmpty)

        // An unrelated message arrives later: the accepted one stays sent, above it.
        await transport.queueSyncEvents([roomMessage("$m2", "Deux", at: 1)])
        await reopened.refreshSync()
        XCTAssertEqual(reopened.messages.map(\.body), ["Bienvenue", "Parti juste à temps", "Deux"])
        XCTAssertEqual(reopened.messages.map(\.deliveryStatus), [.sent, .sent, .sent])
        let attempts = await transport.sendTransactions
        XCTAssertEqual(attempts, [txnId], "sent once, never again")
    }

    /// R3: a failed send the server did receive comes back on a live update (same transaction id, sent by this
    /// account). It becomes a sent message and leaves the store at once, not only at the next first load.
    func testAnEchoOnALiveUpdateSettlesAFailedSend() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let model = try failedSendModel(store, transport)
        let failed = try await failOneSend(model, transport, body: "Arrivé malgré l’erreur")
        XCTAssertEqual(store.count, 1)

        await transport.queueSyncEvents([roomMessage("$arrived", "Arrivé malgré l’erreur", sender: transport.ownUserId,
                                                     transactionId: failed.transactionId)])
        await model.refreshSync()
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue", "Arrivé malgré l’erreur"])
        XCTAssertEqual(model.messages.map(\.deliveryStatus), [.sent, .sent])
        XCTAssertEqual(store.count, 0)
        model.clear()

        // The next first load no longer carries the echo (it is too far back): nothing comes back as not sent.
        let reopened = try failedSendModel(store, transport)
        XCTAssertTrue(reopened.messages.isEmpty)
        await reopened.bootstrap()
        XCTAssertEqual(reopened.messages.map(\.body), ["Bienvenue"])
    }

    /// Security, sender binding: the same transaction id on another member's message settles nothing. The failed message stays
    /// failed, in the store, and the other message shows as theirs.
    func testTheSameTransactionIdFromAnotherMemberSettlesNothing() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let model = try failedSendModel(store, transport)
        let failed = try await failOneSend(model, transport, body: "Le mien")

        await transport.queueSyncEvents([roomMessage("$theirs", "Le leur", transactionId: failed.transactionId)])
        await model.refreshSync()
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue", "Le leur", "Le mien"])
        XCTAssertEqual(model.messages.map(\.deliveryStatus), [.sent, .sent, .failed])
        XCTAssertEqual(model.messages.last?.key, failed.key)
        XCTAssertEqual(model.messages[1].sender, "@guide:community.kodera.test")
        XCTAssertEqual(store.count, 1)
    }

    /// Security, room binding: the channel's address now leads to another room (given to another room, or the
    /// member left and joined another). A failed message written for the first room is never sent to the second:
    /// Try again is refused, the row shows the blocked hint, and Delete works.
    func testTryAgainNeverSendsAFailedMessageToAnotherRoom() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let first = try failedSendModel(store, transport)
        let failed = try await failOneSend(first, transport, body: "Pour l’ancien salon")
        let txnId = try XCTUnwrap(failed.transactionId)
        first.clear()
        await transport.failSends(false)
        await transport.moveToRoom("!elsewhere:community.kodera.test")

        let announced = AnnouncementLog()
        let reopened = try failedSendModel(store, transport, announced: announced)
        await reopened.bootstrap()
        XCTAssertEqual(reopened.messages.map(\.body), ["Bienvenue", "Pour l’ancien salon"])
        XCTAssertEqual(reopened.messages.last?.deliveryStatus, .failed)
        XCTAssertTrue(reopened.canRetrySend, "the channel itself accepts messages")
        XCTAssertFalse(reopened.canRetrySend(transactionId: txnId))
        XCTAssertEqual(reopened.failedSendHint(transactionId: txnId), .blocked)
        XCTAssertNil(reopened.failedSendHint, "the channel has nothing to say")

        await reopened.retryFailedMessage(transactionId: txnId)
        let rooms = await transport.sendRooms
        XCTAssertEqual(rooms, ["!general:community.kodera.test"], "only the first attempt, in its own room")
        XCTAssertEqual(reopened.messages.last?.deliveryStatus, .failed)
        XCTAssertEqual(store.count, 1)

        // A message written in the room the channel now opens on is sent there, as usual.
        reopened.composerText = "Pour le nouveau salon"
        await reopened.sendComposerMessage()
        let roomsAfter = await transport.sendRooms
        XCTAssertEqual(roomsAfter.last, "!elsewhere:community.kodera.test")

        reopened.deleteFailedMessage(transactionId: txnId)
        XCTAssertEqual(store.count, 0)
        XCTAssertEqual(announced.keys, ["conversation.failed.deleted"])
    }

    /// Security, account binding: an entry written by another account than the one the channel loads with is
    /// dropped when it loads. It is never shown with the loaded channel, and never sent.
    func testAFailedSendOfAnotherAccountIsDroppedWhenTheChannelLoads() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let scope = try self.scope()
        store.record(FailedSend(transactionId: "txn-other-account", senderUserId: "@someone-else:community.kodera.test",
                                roomId: "!general:community.kodera.test", body: "Pas à moi", replyToEventId: nil,
                                shownAttachments: [], stagedPayloads: [], uploadedRefs: [], writtenAtMs: 1_000),
                     organisationId: scope.organisationId, channelId: scope.channelId)
        let model = try failedSendModel(store, transport, scope: scope)
        await model.bootstrap()
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue"])
        XCTAssertEqual(store.count, 0)
        XCTAssertFalse(model.canRetrySend(transactionId: "txn-other-account"))
        await model.retryFailedMessage(transactionId: "txn-other-account")
        let attempts = await transport.sendTransactions
        XCTAssertTrue(attempts.isEmpty)
    }

    /// Order: messages that arrive on live updates come above a failed message, which stays at the end with its key,
    /// and new messages never push it out of the timeline.
    func testAFailedMessageStaysAfterMessagesThatArriveLater() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let model = try failedSendModel(store, transport)
        let failed = try await failOneSend(model, transport, body: "Pas parti")

        await transport.queueSyncEvents([roomMessage("$m2", "Deux", at: 1), roomMessage("$m3", "Trois", at: 2)])
        await model.refreshSync()
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue", "Deux", "Trois", "Pas parti"])
        XCTAssertEqual(model.messages.map(\.deliveryStatus), [.sent, .sent, .sent, .failed])
        XCTAssertEqual(model.messages.last?.key, failed.key)

        model.ingestExternalEvents([roomMessage("$m4", "Quatre", at: 3)])
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue", "Deux", "Trois", "Quatre", "Pas parti"])

        let flood = (0..<(MatrixTimelineReducer.maxTimelineMessages + 10)).map {
            roomMessage("$flood\($0)", "Message \($0)", at: 10 + Int64($0))
        }
        await transport.queueSyncEvents(flood)
        await model.refreshSync()
        XCTAssertEqual(model.messages.count, MatrixTimelineReducer.maxTimelineMessages)
        XCTAssertEqual(model.messages.last?.key, failed.key, "never pushed out of the timeline")
        XCTAssertEqual(model.messages.last?.deliveryStatus, .failed)
        XCTAssertEqual(store.count, 1)
    }

    /// Order: Try again moves the message to the end of the timeline with the same key. Once sent it joins the
    /// history above the messages still unsent, and a message that arrives while it is on its way stays above it.
    func testTryAgainMovesTheMessageToTheEndAndKeepsItAfterWhatArrivesMeanwhile() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let model = try failedSendModel(store, transport)
        let one = try await failOneSend(model, transport, body: "Un")
        let two = try await failOneSend(model, transport, body: "Deux")
        await transport.failSends(false)

        await model.retryFailedMessage(transactionId: try XCTUnwrap(two.transactionId))
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue", "Deux", "Un"])
        XCTAssertEqual(model.messages.map(\.deliveryStatus), [.sent, .sent, .failed])
        XCTAssertEqual(model.messages[1].key, two.key)

        await transport.holdSends(true)
        model.launchFencedTask { await model.retryFailedMessage(transactionId: one.transactionId ?? "") }
        let onItsWay = await waitUntil { await transport.sendTransactions.count == 4 }
        XCTAssertTrue(onItsWay)
        XCTAssertEqual(model.messages.last?.deliveryStatus, .sending)
        await transport.queueSyncEvents([roomMessage("$m3", "Trois", at: 3)])
        await model.refreshSync()
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue", "Deux", "Trois", "Un"])
        XCTAssertEqual(model.messages.last?.deliveryStatus, .sending)

        await transport.releaseSends()
        let sent = await waitUntil { model.messages.last?.deliveryStatus == .sent }
        XCTAssertTrue(sent)
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue", "Deux", "Trois", "Un"], "not snapped above Trois")
        XCTAssertEqual(model.messages.last?.key, one.key)
        XCTAssertEqual(store.count, 0)
    }

    /// Order: a new message written while another one failed goes to the end while it is on its way; once sent it
    /// joins the history, and the failed message stays at the end.
    func testANewMessageSentWhileAnotherFailedEndsAboveTheFailedOne() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let model = try failedSendModel(store, transport)
        let failed = try await failOneSend(model, transport, body: "Pas parti")
        await transport.failSends(false)
        await transport.holdSends(true)

        model.composerText = "Parti"
        model.launchFencedTask { await model.sendComposerMessage() }
        let onItsWay = await waitUntil { await transport.sendTransactions.count == 2 }
        XCTAssertTrue(onItsWay)
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue", "Pas parti", "Parti"])
        XCTAssertEqual(model.messages.map(\.deliveryStatus), [.sent, .failed, .sending])

        await transport.releaseSends()
        let sent = await waitUntil { model.messages.contains { $0.body == "Parti" && $0.deliveryStatus == .sent } }
        XCTAssertTrue(sent)
        XCTAssertEqual(model.messages.map(\.body), ["Bienvenue", "Parti", "Pas parti"])
        XCTAssertEqual(model.messages.map(\.deliveryStatus), [.sent, .sent, .failed])
        XCTAssertEqual(model.messages.last?.key, failed.key)
    }

    /// Attachments uploaded before the channel closed are kept with the failed send, so Try again does
    /// not upload them again.
    func testTryAgainDoesNotUploadAgainWhatWasUploadedBeforeTheChannelClosed() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        await transport.acceptUploads()
        await transport.holdSends(true)
        let model = try failedSendModel(store, transport)
        await model.bootstrap()
        model.composerText = "Deux photos"
        model.stageAttachment(try AttachmentUploadPayload(filename: "un.png", contentType: .png, data: Data([1])))
        model.stageAttachment(try AttachmentUploadPayload(filename: "deux.png", contentType: .png, data: Data([2])))
        model.launchFencedTask { await model.sendComposerMessage() }
        let sending = await waitUntil { await transport.sendTransactions.count == 1 }
        XCTAssertTrue(sending)
        let uploadsBeforeClose = await transport.uploadCount
        XCTAssertEqual(uploadsBeforeClose, 2)
        let txnId = try XCTUnwrap(model.messages.last?.transactionId)
        model.clear()
        let kept = try XCTUnwrap(store.sends(organisationId: model.scope.organisationId,
                                             channelId: model.scope.channelId).first)
        XCTAssertEqual(kept.uploadedRefs.map(\.filename), ["un.png", "deux.png"])
        XCTAssertTrue(kept.stagedPayloads.isEmpty)

        await transport.releaseSends()
        let reopened = try failedSendModel(store, transport)
        await reopened.bootstrap()
        await reopened.retryFailedMessage(transactionId: txnId)
        XCTAssertEqual(reopened.messages.last?.deliveryStatus, .sent)
        let uploads = await transport.uploadCount
        XCTAssertEqual(uploads, 2, "nothing uploaded twice")
        let carried = await transport.sendAttachmentCounts
        XCTAssertEqual(carried, [2, 2])
        XCTAssertEqual(store.count, 0)
    }

    /// Accessibility: VoiceOver reads the quoted message a failed reply shows, as the row draws it.
    func testTheFailedRowReadsTheMessageItRepliesTo() async throws {
        let store = FailedSendStore()
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let model = try failedSendModel(store, transport)
        await model.bootstrap()
        model.selectReplyTarget(try XCTUnwrap(model.messages.first))
        let reply = try await failOneSend(model, transport, body: "Bonjour")
        let preview = try XCTUnwrap(reply.replyPreview)
        XCTAssertEqual(preview.bodyExcerpt, "Bienvenue")
        XCTAssertEqual(ConversationMessageRow.failedRowLabel(for: reply),
                       "\(reply.senderDisplayName), \(preview.sender): Bienvenue, Bonjour")
    }

    /// Accessibility: "Unsent message deleted." waits for VoiceOver's current speech (the focus leaving the deleted row)
    /// instead of being cut off by it.
    func testTheDeletionAnnouncementWaitsForVoiceOver() {
        let announcement = ChannelConversationModel.announcement(for: "conversation.failed.deleted")
        XCTAssertEqual(announcement.string, NSLocalizedString("conversation.failed.deleted", comment: ""))
        XCTAssertFalse(announcement.string.isEmpty)
        let queued = announcement.attribute(.accessibilitySpeechQueueAnnouncement, at: 0, effectiveRange: nil)
        XCTAssertEqual(queued as? Bool, true)
    }

    /// The failed-send copy: French and English, plain words, and the old "Tap to retry" line is no longer shown.
    func testFailedSendCopyMatchesTheSpecification() throws {
        let table: [String: [String: String]] = [
            "conversation.failed.status": ["fr": "Non envoyé", "en": "Not sent"],
            "conversation.failed.retry": ["fr": "Réessayer", "en": "Try again"],
            "conversation.failed.delete": ["fr": "Supprimer", "en": "Delete"],
            "conversation.failed.offline_hint": ["fr": "Réessayez quand la connexion revient.",
                                                 "en": "Try again when you’re back online."],
            "conversation.failed.blocked_hint": ["fr": "Ce message ne peut plus être envoyé ici. Vous pouvez le supprimer.",
                                                 "en": "This message can’t be sent here any more. You can delete it."],
            "conversation.failed.deleted": ["fr": "Message non envoyé supprimé.", "en": "Unsent message deleted."],
            "conversation.failed.actions": ["fr": "Actions pour le message non envoyé",
                                            "en": "Actions for the unsent message"],
        ]
        for language in ["fr", "en"] {
            let path = try XCTUnwrap(Bundle.main.path(forResource: language, ofType: "lproj"), language)
            let bundle = try XCTUnwrap(Bundle(path: path))
            for (key, values) in table {
                let value = bundle.localizedString(forKey: key, value: nil, table: nil)
                XCTAssertEqual(value, values[language], "\(language) \(key)")
                // No promise to send later, and no technical words.
                for word in ["Matrix", "sync", "Sync", "queue", "later", "plus tard", "automatique", "automatically"] {
                    XCTAssertFalse(value.contains(word), "\(language) \(key): \(value)")
                }
            }
        }
        let source = try String(contentsOfFile: Self.sourcePath("App/ChannelConversationView.swift"), encoding: .utf8)
        XCTAssertFalse(source.contains("\"conversation.delivery_failed\""), "the old line is no longer displayed")
    }

    static func sourcePath(_ relative: String, file: StaticString = #filePath) -> String {
        URL(fileURLWithPath: "\(file)").deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent(relative).path
    }

    // MARK: Helpers

    /// Closes the conversation when the test ends, on every exit path (a failed assertion or a thrown error
    /// included), then waits until every task it started has returned, cancelled ones included. Held sends are
    /// released first, so none of them waits for a release that will never come. No task outlives the test.
    private func closeAtTearDown(_ model: ChannelConversationModel, _ transport: GatedConversationTransport? = nil) {
        addTeardownBlock { @MainActor in
            model.clear()
            await transport?.releaseSends()
            await model.waitUntilIdle()
        }
    }

    private func fastPollingModel(_ scope: ChannelConversationScope,
                                  _ transport: GatedConversationTransport) -> ChannelConversationModel {
        let model = ChannelConversationModel(scope: scope, transport: transport)
        model.pollIntervalNanoseconds = 10_000_000
        model.maxPollIntervalNanoseconds = 80_000_000
        return model
    }

    private func scope(organisationId: String? = nil, channelId: String = ConversationSceneLifecycleTests.generalId,
                       isConfidential: Bool? = false) throws -> ChannelConversationScope {
        let channel = WorkspaceChannel(id: channelId, kind: .text, name: "general",
                                       templateKey: nil, topic: "", lifecycle: .active, roomState: .ready,
                                       isConfidential: isConfidential)
        return try XCTUnwrap(ChannelConversationScope(organisationId: organisationId ?? orgId, channel: channel))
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

/// Announcements a conversation would have spoken, as catalogue keys.
@MainActor
final class AnnouncementLog {
    var keys: [String] = []
}

/// Holds each room load until released, like a sign-in sheet waiting on the member; cancellation ends it, as
/// cancelling the sheet does.
actor GatedConversationTransport: ChannelConversationTransport {
    nonisolated let ownUserId = "@member:community.kodera.test"
    private var roomId = "!general:community.kodera.test"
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
    private var holdsSends = false
    private var extraBootstrapEvents: [MatrixRawTimelineEvent] = []
    private var answersHeldSendsAfterCancellation = false
    private var queuedSyncEvents: [MatrixRawTimelineEvent] = []
    private var acceptsUploads = false
    /// Transaction ids of every send attempt, in order.
    private(set) var sendTransactions: [String] = []
    /// The room of every send attempt, in order.
    private(set) var sendRooms: [String] = []
    /// How many attachments each send attempt carried, in order.
    private(set) var sendAttachmentCounts: [Int] = []
    private(set) var uploadCount = 0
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
    /// Holds every send until `releaseSends()`; cancellation ends it, as closing the conversation does.
    func holdSends(_ hold: Bool) { holdsSends = hold }
    func releaseSends() { holdsSends = false }
    /// Messages the next loads return after the welcome message, e.g. a send the server did receive.
    func addBootstrapEvents(_ events: [MatrixRawTimelineEvent]) { extraBootstrapEvents += events }
    /// A held send answers once released even if its task was cancelled meanwhile: the server's answer was
    /// already on its way when the conversation closed.
    func answerHeldSendsEvenIfCancelled() { answersHeldSendsAfterCancellation = true }
    /// The next live update brings these messages, as an ordinary (not limited) update.
    func queueSyncEvents(_ events: [MatrixRawTimelineEvent]) { queuedSyncEvents += events }
    /// The channel's address now leads to another room: the next loads return it.
    func moveToRoom(_ room: String) { roomId = room }
    /// Uploads succeed instead of failing.
    func acceptUploads() { acceptsUploads = true }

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
        let events = (welcomeMessages ? [MatrixRawTimelineEvent(
            type: "m.room.message", eventId: "$welcome", sender: "@guide:community.kodera.test",
            originServerTs: 1_700_000_000_000, msgtype: "m.text", body: "Bienvenue"
        )] : []) + extraBootstrapEvents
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
            : queuedSyncEvents.isEmpty
                ? MatrixSyncBatch(nextBatch: "s\(syncCalls + 1)", roomEvents: [:])
                : MatrixSyncBatch(nextBatch: "s\(syncCalls + 1)",
                                  roomDeltas: [roomId: MatrixRoomSyncDelta(events: queuedSyncEvents)])
        queuedSyncEvents = []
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
        sendTransactions.append(transactionId)
        sendRooms.append(roomId)
        sendAttachmentCounts.append(attachments.count)
        // A cancelled send that still waits for its answer is bounded: it never outlives a test that forgot to
        // release it by more than this.
        let deadline = Date().addingTimeInterval(10)
        while holdsSends && (answersHeldSendsAfterCancellation || !Task.isCancelled) && Date() < deadline {
            if Task.isCancelled { await Task.yield() } else { try? await Task.sleep(nanoseconds: 1_000_000) }
        }
        if Task.isCancelled && !answersHeldSendsAfterCancellation { throw .signedOut }
        if sendsFail { throw .serviceUnavailable }
        return "$sent-\(transactionId)"
    }

    func editMessage(roomId: String, transactionId: String, targetEventId: String, newBody: String)
        async throws(MatrixClientFailure) -> String { "$edit" }

    func redactEvent(roomId: String, transactionId: String, targetEventId: String)
        async throws(MatrixClientFailure) -> String { "$redact" }

    func sendReaction(roomId: String, transactionId: String, targetEventId: String, emojiKey: String)
        async throws(MatrixClientFailure) -> String { "$react" }

    func uploadAttachment(organisationId: String, channelId: String, payload: AttachmentUploadPayload)
        async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        guard acceptsUploads, let id = (try? UuidV7Identifier.mint())?.description,
              let ref = try? AttachmentMetadataRef(id: id, filename: payload.filename, contentType: payload.contentType,
                                                   sizeBytes: payload.data.count) else {
            throw .serviceUnavailable
        }
        uploadCount += 1
        return ref
    }
}

extension ConversationSceneLifecycleTests {
    private func timelineMessage(
        _ key: String, at timestamp: Int64, sender: String = "@alex:example.org",
        status: MatrixDeliveryStatus = .sent, redacted: Bool = false, replyTo: String? = nil,
        reply: MatrixReplyPreview? = nil
    ) -> MatrixTimelineMessage {
        MatrixTimelineMessage(key: key, eventId: key, transactionId: nil, sender: sender,
                              senderDisplayName: "Alex", body: key, originServerTs: timestamp,
                              deliveryStatus: status, isRedacted: redacted, replyToEventId: replyTo, replyPreview: reply)
    }

    private var utcCalendar: Calendar {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .gmt
        return calendar
    }

    func testCalendarDaySeparatorsAcrossSpringClockChange() throws {
        var calendar = utcCalendar
        calendar.timeZone = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        // Midnight on March 10 follows a 23-hour Sunday.
        let now = try XCTUnwrap(calendar.date(from: DateComponents(year: 2025, month: 3, day: 10)))
        let todayTs = Int64(now.timeIntervalSince1970) * 1000
        let saturday = try XCTUnwrap(calendar.date(byAdding: .day, value: -2, to: now))
        let old = timelineMessage("old", at: Int64(saturday.timeIntervalSince1970) * 1000)
        let yesterday = timelineMessage("yesterday", at: todayTs - 1)
        let today = timelineMessage("today", at: todayTs)
        let next = timelineMessage("next", at: todayTs + 1)
        let items = ConversationTimelineGrouping.buildItems(messages: [old, yesterday, today, next],
                                                            now: now, calendar: calendar)
        XCTAssertEqual(items, [
            .daySeparator(id: "day:old", bucket: .date(saturday)), .message(old, isGroupedContinuation: false),
            .daySeparator(id: "day:yesterday", bucket: .yesterday), .message(yesterday, isGroupedContinuation: false),
            .daySeparator(id: "day:today", bucket: .today), .message(today, isGroupedContinuation: false),
            .message(next, isGroupedContinuation: true),
        ])
        XCTAssertEqual(items.last?.id, next.key)
    }

    func testGroupingUsesAdjacentTimestampsAndCanonicalSender() {
        let start = timelineMessage("first", at: 1)
        let boundary = timelineMessage("five minutes", at: 300_001)
        let tooLate = timelineMessage("over five minutes", at: 600_002)
        let skew = timelineMessage("skew", at: 600_001)
        let other = timelineMessage("same display name", at: 600_002, sender: "@alex:elsewhere.org")
        let unknown = timelineMessage("unknown", at: 600_003, sender: "")
        let anotherUnknown = timelineMessage("another unknown", at: 600_004, sender: "")
        let items = ConversationTimelineGrouping.buildItems(
            messages: [start, boundary, tooLate, skew, other, unknown, anotherUnknown], calendar: utcCalendar
        )
        XCTAssertEqual(Array(items.dropFirst()), [
            .message(start, isGroupedContinuation: false), .message(boundary, isGroupedContinuation: true),
            .message(tooLate, isGroupedContinuation: false), .message(skew, isGroupedContinuation: false),
            .message(other, isGroupedContinuation: false), .message(unknown, isGroupedContinuation: false),
            .message(anotherUnknown, isGroupedContinuation: false),
        ])
    }

    func testFailedAndRedactedMessagesStandAloneAndRepliesStartGroups() {
        let first = timelineMessage("first", at: 1)
        let failed = timelineMessage("failed", at: 2, status: .failed)
        let afterFailed = timelineMessage("after failed", at: 3)
        let redacted = timelineMessage("redacted", at: 4, redacted: true)
        let afterRedacted = timelineMessage("after redacted", at: 5)
        let reply = timelineMessage("reply", at: 6, reply: MatrixReplyPreview(eventId: "first", sender: "Alex",
                                                                               bodyExcerpt: "first"))
        let sending = timelineMessage("sending", at: 6, status: .sending)
        let messages = [first, failed, afterFailed, redacted, afterRedacted, reply, sending]
        let items = ConversationTimelineGrouping.buildItems(messages: messages, calendar: utcCalendar)
        XCTAssertEqual(Array(items.dropFirst()), messages.map { .message($0, isGroupedContinuation: $0 == sending) })
    }

    func testReplyToEvictedParentStartsANewGroup() {
        let first = timelineMessage("first", at: 1)
        let reply = timelineMessage("reply", at: 2, replyTo: "$evicted")
        XCTAssertNil(reply.replyPreview)
        let items = ConversationTimelineGrouping.buildItems(messages: [first, reply], calendar: utcCalendar)
        XCTAssertEqual(items.last, .message(reply, isGroupedContinuation: false))
    }

    func testReplyRequiresASentUnredactedMessageWithAnEventID() {
        var message = timelineMessage("message", at: 1)
        XCTAssertTrue(ChannelConversationModel.canReply(to: message))
        message.isRedacted = true
        XCTAssertFalse(ChannelConversationModel.canReply(to: message))
        message.isRedacted = false
        message.deliveryStatus = .failed
        XCTAssertFalse(ChannelConversationModel.canReply(to: message))
        message.deliveryStatus = .sending
        XCTAssertFalse(ChannelConversationModel.canReply(to: message))
        message.eventId = nil
        XCTAssertFalse(ChannelConversationModel.canReply(to: message))
        message.deliveryStatus = .sent
        XCTAssertFalse(ChannelConversationModel.canReply(to: message))
    }

    func testUndatedRunsAndRecurringDaysKeepDistinctScrollTargets() {
        let now = Date(timeIntervalSince1970: 1)
        let neg = timelineMessage("neg", at: -5)
        let a = timelineMessage("a", at: 0)
        let b = timelineMessage("b", at: 0)
        let c = timelineMessage("c", at: 1)
        let d = timelineMessage("d", at: 0)
        let e = timelineMessage("e", at: 2)
        let items = ConversationTimelineGrouping.buildItems(messages: [neg, a, b, c, d, e], now: now, calendar: utcCalendar)
        XCTAssertEqual(items, [
            .message(neg, isGroupedContinuation: false),
            .message(a, isGroupedContinuation: false), .message(b, isGroupedContinuation: false),
            .daySeparator(id: "day:c", bucket: .today), .message(c, isGroupedContinuation: false),
            .message(d, isGroupedContinuation: false),
            .daySeparator(id: "day:e", bucket: .today), .message(e, isGroupedContinuation: false),
        ])
        XCTAssertEqual(Set(items.map(\.id)).count, items.count)
        XCTAssertTrue(ConversationTimelineGrouping.buildItems(messages: []).isEmpty)
    }

    func testDateAndTimeFormattingUsesProvidedLocaleAndTimeZone() throws {
        let fr = Locale(identifier: "fr_FR")
        let en = Locale(identifier: "en_US")
        let eastern = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        let date = try XCTUnwrap(utcCalendar.date(from: DateComponents(year: 2024, month: 1, day: 2, hour: 1, minute: 32)))
        let now = try XCTUnwrap(utcCalendar.date(from: DateComponents(year: 2025, month: 2, day: 1)))
        func header(_ bucket: ConversationDayBucket, _ locale: Locale, _ zone: TimeZone) -> String {
            ConversationTimelineGrouping.formatDateHeader(bucket, locale: locale, timeZone: zone, now: now,
                                                         calendar: utcCalendar, todayLabel: "T", yesterdayLabel: "Y")
        }
        XCTAssertEqual(header(.today, en, eastern), "T")
        XCTAssertEqual(header(.yesterday, fr, .gmt), "Y")
        XCTAssertEqual(header(.date(date), fr, .gmt), "2 janvier 2024")
        XCTAssertEqual(header(.date(date), en, eastern), "January 1, 2024")
        let sameYearNow = try XCTUnwrap(utcCalendar.date(from: DateComponents(year: 2024, month: 6, day: 1)))
        XCTAssertEqual(
            ConversationTimelineGrouping.formatDateHeader(.date(date), locale: fr, timeZone: .gmt, now: sameYearNow,
                                                         calendar: utcCalendar, todayLabel: "T", yesterdayLabel: "Y"),
            "2 janvier"
        )
        XCTAssertEqual(
            ConversationTimelineGrouping.formatDateHeader(.date(date), locale: en, timeZone: eastern, now: sameYearNow,
                                                         calendar: utcCalendar, todayLabel: "T", yesterdayLabel: "Y"),
            "January 1"
        )

        let ts = Int64(date.timeIntervalSince1970) * 1000
        let time = ConversationTimelineGrouping.formatMessageTime
        XCTAssertEqual(time(ts, fr, eastern), "20:32")
        let english = try XCTUnwrap(time(ts, en, .gmt))
        XCTAssertEqual(english.split(whereSeparator: \.isWhitespace), ["1:32", "AM"])
        XCTAssertNil(time(0, en, .gmt))
        XCTAssertNil(time(-1, fr, eastern))
    }
}

extension ConversationSceneLifecycleTests {
    func testJumpButtonAppearsWhenLeavingBottomAndCountsNewMessages() {
        let initial = ConversationJumpState()
        XCTAssertTrue(initial.isAtBottom)
        XCTAssertFalse(initial.shouldShowJumpButton)
        XCTAssertEqual(initial.unreadBelowCount, 0)

        let away = ConversationJumpState.reduce(current: initial, isNowAtBottom: false,
                                                newAppendedCount: 0, isOwnMessage: false)
        XCTAssertTrue(away.shouldShowJumpButton)
        XCTAssertEqual(away.unreadBelowCount, 0)

        let first = ConversationJumpState.reduce(current: away, isNowAtBottom: false,
                                                 newAppendedCount: 2, isOwnMessage: false)
        let next = ConversationJumpState.reduce(current: first, isNowAtBottom: false,
                                                newAppendedCount: 3, isOwnMessage: false)
        XCTAssertEqual(next, ConversationJumpState(isAtBottom: false, unreadBelowCount: 5))
        XCTAssertEqual(ConversationJumpState.reduce(current: next, isNowAtBottom: false,
                                                    newAppendedCount: -1, isOwnMessage: false), next)
    }

    func testReturningToBottomOrSendingOwnMessageClearsUnreadCount() {
        let away = ConversationJumpState(isAtBottom: false, unreadBelowCount: 4)
        XCTAssertEqual(ConversationJumpState.reduce(current: away, isNowAtBottom: true,
                                                    newAppendedCount: 2, isOwnMessage: false), ConversationJumpState())
        XCTAssertEqual(ConversationJumpState.reduce(current: away, isNowAtBottom: false,
                                                    newAppendedCount: 1, isOwnMessage: true), ConversationJumpState())
    }

    func testTrailingFailedSendDoesNotHideAppendsOrCountDeletionAndBackfill() {
        let a = timelineMessage("A", at: 1)
        let b = timelineMessage("B", at: 2)
        let c = timelineMessage("C", at: 3)
        let failed = timelineMessage("F", at: 4, status: .failed)
        let old = timelineMessage("OLD", at: 0)
        let keys = ConversationJumpState.acknowledgedKeys(in:)
        let previousTail = keys([a, b, failed]).last
        XCTAssertEqual(previousTail, "B")

        let count = ConversationJumpState.appendedAcknowledgedCount(previousLastKey:acknowledgedKeys:)
        XCTAssertEqual(count(nil, keys([a, b, failed])), 0)
        XCTAssertEqual(count(previousTail, keys([a, b, c, failed])), 1)
        XCTAssertEqual(count(previousTail, keys([a, b])), 0)
        XCTAssertEqual(count(previousTail, keys([old, a, b, failed])), 0)
    }

    func testAcknowledgedTailCountsOnlyAppendsAtCapacity() {
        let rows = (0...250).map { timelineMessage(String($0), at: Int64($0)) }
        let failed = timelineMessage("F", at: 500, status: .failed)
        let keys = ConversationJumpState.acknowledgedKeys(in:)
        let previousTail = keys(Array(rows.prefix(249)) + [failed]).last
        let current = keys(Array(rows.suffix(249)) + [failed])
        XCTAssertEqual(ConversationJumpState.appendedAcknowledgedCount(
            previousLastKey: previousTail, acknowledgedKeys: current
        ), 2)
        XCTAssertEqual(ConversationJumpState.appendedAcknowledgedCount(
            previousLastKey: "evicted", acknowledgedKeys: current
        ), 249)
    }

    func testLocalSendScrollRevisionAdvancesOnlyWhenSendOrRetryEnqueues() async throws {
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let model = ChannelConversationModel(scope: try scope(), transport: transport)
        closeAtTearDown(model, transport)
        await model.bootstrap()
        XCTAssertEqual(model.localSendScrollRevision, 0)

        // Blank composer returns early without mutating messages or advancing the scroll revision.
        model.composerText = "   "
        await model.sendComposerMessage()
        XCTAssertEqual(model.localSendScrollRevision, 0)

        // Failing send still enqueues the local row and advances the scroll revision once.
        await transport.failSends(true)
        model.composerText = "Bonjour"
        await model.sendComposerMessage()
        XCTAssertEqual(model.localSendScrollRevision, 1)
        let txnId = try XCTUnwrap(model.messages.last?.transactionId)

        // Unknown transaction id does not advance the revision.
        await model.retryFailedMessage(transactionId: "unknown-txn")
        XCTAssertEqual(model.localSendScrollRevision, 1)

        // Valid retry re-enqueues the row at the tail and advances the revision.
        await transport.failSends(false)
        await model.retryFailedMessage(transactionId: txnId)
        XCTAssertEqual(model.localSendScrollRevision, 2)
    }
}
