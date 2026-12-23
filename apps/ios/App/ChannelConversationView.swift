import PhotosUI
import SwiftUI
import UIKit
import KoderaClient
import KoderaDomain

struct ChannelConversationScope: Equatable, Hashable, Identifiable, Sendable {
    let organisationId: String
    let channelId: String
    let directRoomId: String?
    let channelName: String
    let channelTopic: String
    let kind: WorkspaceChannelKind
    let isConfidential: Bool?
    let roomState: WorkspaceChannelRoomState

    var isDirectMessage: Bool { directRoomId != nil }
    var id: String { "\(organisationId):\(directRoomId ?? channelId)" }

    init?(organisationId: String, channel: WorkspaceChannel) {
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(channel.id),
              channel.lifecycle == .active else {
            return nil
        }
        self.organisationId = organisationId
        self.channelId = channel.id
        self.directRoomId = nil
        self.channelName = channel.name
        self.channelTopic = channel.topic
        self.kind = channel.kind
        self.roomState = channel.roomState
        self.isConfidential = channel.isConfidential
    }

    init?(organisationId: String, directRoomId: String, title: String, isConfidential: Bool? = false) {
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              DirectConversations.isMatrixRoomId(directRoomId) else {
            return nil
        }
        let cleaned = title.trimmingCharacters(in: .whitespacesAndNewlines)
        self.organisationId = organisationId
        self.channelId = directRoomId
        self.directRoomId = directRoomId
        self.channelName = cleaned.isEmpty ? directRoomId : cleaned
        self.channelTopic = ""
        self.kind = .text
        self.roomState = .ready
        self.isConfidential = isConfidential
    }
}

/// Session-fenced view model driving a single channel's live Matrix timeline, optimistic sends,
/// replies, single-grapheme reactions, and Core-scoped attachments.
@MainActor
final class ChannelConversationModel: ObservableObject {
    /// Why Try again is disabled on a failed message, when there is something true to say about it.
    enum FailedSendHint: Equatable {
        /// The connection is lost.
        case offline
        /// The channel is confidential, its confidentiality is unknown, or it does not accept plain messages.
        case blocked

        var key: String {
            switch self {
            case .offline: "conversation.failed.offline_hint"
            case .blocked: "conversation.failed.blocked_hint"
            }
        }
    }

    let scope: ChannelConversationScope
    let fence: SessionFence
    /// The session's failed sends. The conversation reads its channel's entries when it starts and writes there
    /// as sends fail, succeed or are deleted; closing it only detaches.
    let failedSends: FailedSendStore
    private let announce: @MainActor (String) -> Void
    private let transport: (any ChannelConversationTransport)?
    private let onAuthenticatedSync: (String, MatrixSyncBatch) -> Void
    private let onTransportFailure: (MatrixClientFailure) -> Void
    private let onSecurityBoundaryChanged: () -> Void
    private let onMessagesChanged: () -> Void
    private var reducer: MatrixTimelineReducer
    @Published private var roomId: String?
    var loadedRoomId: String? { roomId }
    private final class UploadTicketState: @unchecked Sendable {
        enum TicketOutcome {
            case recorded
            case cancelImmediately(String)
            case alreadyClosed
        }

        private let lock = NSLock()
        private var ticketId: String?
        private var closed = false
        private var cancelled = false

        func recordTicket(_ id: String) -> TicketOutcome {
            lock.withLock {
                if closed { return .alreadyClosed }
                if cancelled { return .cancelImmediately(id) }
                ticketId = id
                return .recorded
            }
        }

        func markCancelled() -> String? {
            lock.withLock {
                cancelled = true
                let id = ticketId
                ticketId = nil
                return id
            }
        }

        func closeIfNotCancelled() -> Bool {
            lock.withLock {
                if cancelled { return false }
                closed = true
                ticketId = nil
                return true
            }
        }
    }

    @Published private(set) var activeUploadTransactionIds: [String] = []
    private var activeUploadCancels: [String: () -> Void] = [:]
    private var activeUploadTickets: [String: String] = [:]
    private var activeUploadStepBoxes: [String: UploadTicketState] = [:]
    private var cancelledUploadTransactions: Set<String> = []
    var inFlightUploadAttachmentId: String? {
        activeUploadTransactionIds.last.flatMap { activeUploadTickets[$0] }
    }
    var canCancelInFlightUpload: Bool { !activeUploadTransactionIds.isEmpty && !fence.isInvalidated }
    private var requiresFullSync = false
    private var sinceToken: String?
    /// Every send not confirmed yet (sending or failed), with what Try again needs.
    private var outbounds: [String: FailedSend] = [:]
    private var localReactionCounter: Int = 0
    private var syncLoopTask: Task<Void, Never>?
    private var syncLoopGeneration = 0
    /// The loop generation whose first load is in flight. A stop aimed at that loop waits for the load to return.
    private var firstLoadGeneration: Int?
    private var syncLoopStopRequested = false
    private var consecutiveRefreshFailures = 0
    private var actionTasks: [UUID: Task<Void, Never>] = [:]
    /// Every task this conversation started that has not returned yet, cancelled ones included: the actions and the
    /// live loop. `waitUntilIdle()` waits for them.
    private var runningTasks: [UUID: Task<Void, Never>] = [:]
    /// Told when the server accepted a send of this channel that a conversation closed earlier was waiting on.
    private var acceptedObservation: UUID?

    /// Pause between two live updates; failed updates double it, up to `maxPollIntervalNanoseconds`.
    var pollIntervalNanoseconds: UInt64 = 4_000_000_000
    var maxPollIntervalNanoseconds: UInt64 = 60_000_000_000

    @Published private(set) var isConfidential: Bool?
    @Published private(set) var isForeground = true
    @Published private(set) var plaintextAllowed = false
    /// What the member sees: the loaded messages without those of blocked senders.
    @Published private(set) var messages: [MatrixTimelineMessage] = []
    private var blockedSenders: Set<String>
    /// Incremented synchronously after a local send or failed-send retry mutates `messages`.
    @Published private(set) var localSendScrollRevision: Int = 0
    @Published var composerText: String = ""
    @Published var activeReplyTarget: MatrixTimelineMessage?
    @Published private(set) var stagedAttachments: [AttachmentUploadPayload] = []
    /// A first load or a live update is in flight. Only one runs at a time.
    @Published private(set) var isSyncing: Bool = false
    /// The channel could not be loaded (no conversation service, or the first load failed). Nothing retries it
    /// until the member asks or the app comes back to the foreground.
    @Published private(set) var loadFailed = false
    /// The channel loaded, then a live update failed. Messages stay; updates retry with a growing pause.
    @Published private(set) var connectionLost = false
    /// Why the last load or update failed, for the exchange's own notices. Cleared by the next success.
    @Published private(set) var lastFailure: MatrixClientFailure?
    /// The exchange's notices (`AppSessionModel.messagesNoticeKey`), given only while the exchange is on:
    /// switched off, every failure keeps today's copy.
    private let exchangeNoticeKey: ((MatrixClientFailure) -> String?)?
    /// This homeserver ended the member's access (exchange `403`): terminal for the channel. Nothing runs by
    /// itself any more (no poll, no return-to-app load), and the interface offers no retry. The Core
    /// session, its realm grant and other homeservers are untouched (SRV-ADR-0027, `403`).
    @Published private(set) var accessEnded = false

    /// What the timeline shows in place of, or above, the messages.
    enum TimelinePlaceholder: Equatable { case loading, failed, empty }

    /// What a failed first load says, and its optional recovery action.
    struct LoadNotice: Equatable {
        /// `nil` when the action says it all ("Open messages").
        let textKey: String?
        /// `nil` when access has ended and the interface must offer no retry.
        let actionKey: String?

        static let generic = LoadNotice(textKey: "conversation.load_failed", actionKey: "conversation.load_retry")
    }

    /// With the exchange on: ended access has no action; "Messages are not available yet" and "Try again in a
    /// moment" offer Try again, or "Open messages" where the sign-in sheet may stand in.
    /// Switched off: today's "Couldn't load messages" with Try again.
    var loadNotice: LoadNotice {
        guard let exchangeNoticeKey, let lastFailure else { return .generic }
        if lastFailure == .interactionRequired { return LoadNotice(textKey: nil, actionKey: "messages.open") }
        guard let key = exchangeNoticeKey(lastFailure) else { return .generic }
        return LoadNotice(textKey: key, actionKey: lastFailure == .accessEnded ? nil : "conversation.load_retry")
    }

    var timelinePlaceholder: TimelinePlaceholder? {
        if roomId == nil { return loadFailed ? .failed : .loading }
        // A lost connection is not proof that the channel is empty: the status line speaks for it.
        return messages.isEmpty && !connectionLost ? .empty : nil
    }

    /// The single channel-level status line, or nil when there is nothing to say. A first load speaks through
    /// the timeline instead, and a failed send through its own message row.
    var channelStatusKey: String? {
        guard roomId != nil else { return nil }
        // Lost access is terminal: it is said before the channel's confidentiality, whatever that is.
        if connectionLost, accessEnded, let key = exchangeNoticeKey?(.accessEnded) { return key }
        if isConfidential != false { return "conversation.status_secure_transport_required" }
        if connectionLost {
            return lastFailure.flatMap { exchangeNoticeKey?($0) } ?? "conversation.status_connection_lost"
        }
        return plaintextAllowed ? nil : "conversation.status_secure_transport_required"
    }

    /// The action under a loaded channel's status line: "Open messages" where the sign-in sheet may stand in
    /// for an unavailable exchange (the exchange on, the platform's fallback available), else nothing (the
    /// header's refresh button stays the way to try again unless access has ended).
    var channelStatusActionKey: String? {
        guard roomId != nil, connectionLost, exchangeNoticeKey != nil, lastFailure == .interactionRequired else { return nil }
        return "messages.open"
    }

    /// What VoiceOver announces when a loaded channel's update fails: the notice the status line now shows,
    /// or the action it offers when that action is the way on. `nil` while nothing failed.
    var connectionAnnouncementKey: String? {
        guard roomId != nil, connectionLost else { return nil }
        return channelStatusActionKey ?? channelStatusKey
    }

    var isSyncLoopRunning: Bool { syncLoopTask != nil }

    var hasLoaded: Bool { roomId != nil }

    /// The channel is loaded on a conversation service, so the composer can be used.
    var isComposerAvailable: Bool { transport != nil && roomId != nil && !fence.isInvalidated }

    /// Writing and attaching are allowed right now (content aside).
    var canCompose: Bool {
        isComposerAvailable && isForeground && plaintextAllowed && isConfidential == false
    }

    init(
        scope: ChannelConversationScope,
        transport: (any ChannelConversationTransport)? = nil,
        ownUserId: String = "@me:kodera.local",
        fence: SessionFence = SessionFence(),
        initialForeground: Bool = true,
        failedSends: FailedSendStore = FailedSendStore(),
        blockedSenders: Set<String> = [],
        announce: @escaping @MainActor (String) -> Void = ChannelConversationModel.postAnnouncement,
        onAuthenticatedSync: @escaping (String, MatrixSyncBatch) -> Void = { _, _ in },
        onTransportFailure: @escaping (MatrixClientFailure) -> Void = { _ in },
        onSecurityBoundaryChanged: @escaping () -> Void = {},
        onMessagesChanged: @escaping () -> Void = {},
        exchangeNoticeKey: ((MatrixClientFailure) -> String?)? = nil
    ) {
        self.exchangeNoticeKey = exchangeNoticeKey
        self.onAuthenticatedSync = onAuthenticatedSync
        self.onTransportFailure = onTransportFailure
        self.onSecurityBoundaryChanged = onSecurityBoundaryChanged
        self.onMessagesChanged = onMessagesChanged
        self.scope = scope
        self.isConfidential = scope.isConfidential
        self.transport = transport
        self.fence = fence
        self.isForeground = initialForeground
        self.failedSends = failedSends
        self.blockedSenders = blockedSenders
        self.announce = announce
        let stored = fence.isInvalidated
            ? [] : failedSends.sends(organisationId: scope.organisationId, channelId: scope.channelId)
        // Before the channel loads, a failed message from an earlier visit keeps its author.
        let effectiveUser = stored.first?.senderUserId ?? transport?.ownUserId ?? ownUserId
        self.reducer = MatrixTimelineReducer(ownUserId: effectiveUser)
        // Failed messages from an earlier visit come back at once, so Delete works while the channel loads.
        for send in stored {
            outbounds[send.transactionId] = send
            putBack(send, as: .failed)
        }
        publishTimeline()
        if !fence.isInvalidated {
            acceptedObservation = failedSends.observeAccepted(organisationId: scope.organisationId,
                                                              channelId: scope.channelId) { [weak self] in
                self?.serverAccepted(transactionId: $0, eventId: $1)
            }
        }
    }

    /// Every loaded message, those of blocked senders included. Only sender verification reads it, so a block known
    /// by membership alone can still be matched; nothing of it is shown.
    var loadedMessages: [MatrixTimelineMessage] { reducer.messages }

    /// Hides or shows messages at once when the member's blocks change. Nothing is loaded again: the reducer keeps
    /// the hidden messages, so an unblocked sender's come back in their place.
    func setBlockedSenders(_ senders: Set<String>) {
        guard !fence.isInvalidated, blockedSenders != senders else { return }
        blockedSenders = senders
        publishTimeline()
        if roomId != nil, !accessEnded { onMessagesChanged() }
    }

    private func publishTimeline() {
        messages = Self.visibleMessages(reducer.messages, blockedSenders: blockedSenders, ownUserId: reducer.ownUserId)
        if let target = activeReplyTarget, target.sender != reducer.ownUserId, blockedSenders.contains(target.sender) {
            activeReplyTarget = nil
        }
    }

    /// The member's own messages always stay. A reply to a hidden message stays too, without the quote.
    static func visibleMessages(_ loaded: [MatrixTimelineMessage], blockedSenders: Set<String>,
                                ownUserId: String) -> [MatrixTimelineMessage] {
        let hidden = blockedSenders.subtracting([ownUserId])
        guard !hidden.isEmpty else { return loaded }
        let hiddenEventIds = Set(loaded.compactMap { hidden.contains($0.sender) ? $0.eventId : nil })
        return loaded.compactMap { message in
            guard !hidden.contains(message.sender) else { return nil }
            guard let target = message.replyToEventId, hiddenEventIds.contains(target) else { return message }
            var unquoted = message
            unquoted.replyPreview = nil
            return unquoted
        }
    }

    /// The server accepted a send of this channel that a conversation closed in the meantime was waiting on, while
    /// this one shows it as unsent (copied from the store when it opened). It becomes a sent message here too, and
    /// Try again and Delete no longer apply to it.
    private func serverAccepted(transactionId: String, eventId: String) {
        guard !fence.isInvalidated, outbounds.removeValue(forKey: transactionId) != nil else { return }
        reducer.acknowledgeOptimisticSend(transactionId: transactionId, eventId: eventId)
        // Sent, it joins the channel's history; messages still unsent stay after it.
        applyFromServer([]) {}
    }

    /// Speaks a short confirmation once the timeline has changed: on the next turn of the main queue, so the row
    /// it is about is already gone, and queued behind what VoiceOver is saying (the focus leaving a deleted row,
    /// for one) instead of being cut off by it.
    static func postAnnouncement(_ key: String) {
        DispatchQueue.main.async {
            MainActor.assumeIsolated {
                UIAccessibility.post(notification: .announcement, argument: announcement(for: key))
            }
        }
    }

    /// The announcement for a catalogue key, marked to wait for VoiceOver's current speech.
    static func announcement(for key: String) -> NSAttributedString {
        NSAttributedString(string: NSLocalizedString(key, comment: ""),
                           attributes: [.accessibilitySpeechQueueAnnouncement: true])
    }

    static func canReply(to message: MatrixTimelineMessage) -> Bool {
        !message.isRedacted && message.deliveryStatus == .sent && message.eventId != nil
    }

    static func canReact(to message: MatrixTimelineMessage) -> Bool {
        canReply(to: message)
    }

    var hasLiveTransport: Bool {
        transport != nil
    }

    /// A failed send can be retried right now. While the channel status line says the connection is lost (or
    /// not secure), the row's "Tap to retry" is disabled instead of doing nothing.
    var canRetrySend: Bool {
        !fence.isInvalidated && isForeground && isConfidential == false && (transport == nil || plaintextAllowed)
    }

    /// The hint under a failed message whose Try again is disabled. It follows the channel status line, so it
    /// only says what is true: nothing while the channel loads or the app is in the background.
    var failedSendHint: FailedSendHint? {
        guard !canRetrySend, !fence.isInvalidated, isForeground else { return nil }
        switch channelStatusKey {
        case "conversation.status_connection_lost": return .offline
        case "conversation.status_secure_transport_required": return .blocked
        default: return nil
        }
    }

    /// Whether this failed message can be tried again now: the channel allows it, and the message was written for
    /// the room the channel opened on. One written for another room (the channel's address now leads elsewhere)
    /// is never sent there; it can only be deleted.
    func canRetrySend(transactionId: String?) -> Bool {
        guard canRetrySend, let transactionId, let send = outbounds[transactionId] else { return false }
        return send.roomId == roomId
    }

    /// The hint under this failed message: the blocked hint when it was written for another room than the one the
    /// channel opened on, otherwise the channel's (`failedSendHint`).
    func failedSendHint(transactionId: String?) -> FailedSendHint? {
        if hasLoaded, !fence.isInvalidated, isForeground,
           let transactionId, let send = outbounds[transactionId], send.roomId != roomId {
            return .blocked
        }
        return failedSendHint
    }

    /// A failed message can be deleted in every channel state, as long as the conversation is open.
    var canDeleteFailedSend: Bool { !fence.isInvalidated }

    var canSend: Bool {
        canCompose
            && (!composerText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || !stagedAttachments.isEmpty)
    }

    func launchFencedTask(_ operation: @escaping @MainActor () async -> Void) {
        guard !fence.isInvalidated else { return }
        let id = UUID()
        let task = Task { @MainActor [weak self] in
            defer {
                self?.actionTasks.removeValue(forKey: id)
                self?.runningTasks.removeValue(forKey: id)
            }
            guard let self, !self.fence.isInvalidated, !Task.isCancelled else { return }
            await operation()
        }
        actionTasks[id] = task
        runningTasks[id] = task
    }

    /// Waits until every task this conversation started has returned, cancelled ones included. After `clear()`,
    /// which cancels them, this is how a caller knows none of them is still running.
    func waitUntilIdle() async {
        while let running = runningTasks.first {
            await running.value.value
            runningTasks.removeValue(forKey: running.key)
        }
    }

    func updateChannelSecurity(isConfidential: Bool?) {
        guard !fence.isInvalidated, self.isConfidential != isConfidential else { return }
        self.isConfidential = isConfidential
        if isConfidential != false { onSecurityBoundaryChanged() }
        plaintextAllowed = false
        launchFencedTask { [weak self] in
            guard let self else { return }
            await self.transport?.updateChannelSecurity(organisationId: self.scope.organisationId, channelId: self.scope.channelId, isConfidential: isConfidential)
        }
    }

    func setForeground(_ active: Bool) {
        guard isForeground != active else { return }
        isForeground = active
        if active { startSyncLoop() } else { stopSyncLoop() }
    }

    /// `memberTapped`: started by the member's own Try again, "Open messages" or refresh. Only that loop's
    /// first load may let the sign-in sheet stand in for an unavailable exchange, and only it may ask a
    /// homeserver that ended the member's access again.
    func startSyncLoop(memberTapped: Bool = false) {
        guard isForeground, !fence.isInvalidated, memberTapped || !accessEnded else { return }
        // A stop that was waiting for the first load to finish is withdrawn: that loop carries on.
        syncLoopStopRequested = false
        guard syncLoopTask == nil else { return }
        syncLoopGeneration &+= 1
        let generation = syncLoopGeneration
        let id = UUID()
        let task = Task { [weak self] in
            await self?.runSyncLoop(generation: generation, memberTapped: memberTapped)
            self?.runningTasks.removeValue(forKey: id)
            guard let self, self.syncLoopGeneration == generation else { return }
            self.syncLoopTask = nil
        }
        syncLoopTask = task
        runningTasks[id] = task
    }

    private func runSyncLoop(generation: Int, memberTapped: Bool) async {
        // A loop cancelled before it started must not load anything: its replacement does. The member's tap goes
        // with this loop's first load and is spent by it, whatever that load comes to.
        guard !Task.isCancelled, syncLoopGeneration == generation, !fence.isInvalidated, isForeground else { return }
        if roomId == nil {
            firstLoadGeneration = generation
            let loaded = await bootstrap(allowsInteractiveFallback: memberTapped)
            if firstLoadGeneration == generation { firstLoadGeneration = nil }
            // A channel that could not be loaded waits for "Try again" or the next return to the app:
            // retrying on its own would reopen the sign-in sheet again and again.
            guard loaded else { return }
        } else {
            // Opening the channel, coming back to the app or "Try again": the sign-in sheet may open here.
            await refreshSync(allowsSignInPrompt: true, allowsInteractiveFallback: memberTapped)
        }
        guard transport != nil else { return }
        while !isPollingStopped(generation) {
            try? await Task.sleep(nanoseconds: nextPollDelay)
            guard !isPollingStopped(generation) else { break }
            // Polling never opens the sign-in sheet; an expired session shows as a lost connection.
            await refreshSync(allowsSignInPrompt: false)
        }
    }

    /// Polling also stops for good once the homeserver ended the member's access: it never retries by itself.
    private func isPollingStopped(_ generation: Int) -> Bool {
        Task.isCancelled || fence.isInvalidated || syncLoopStopRequested || syncLoopGeneration != generation
            || accessEnded
    }

    /// 4 s, then 8, 16, 32 and at most 60 s while updates keep failing.
    var nextPollDelay: UInt64 {
        let doublings = UInt64(min(consecutiveRefreshFailures, 4))
        return min(pollIntervalNanoseconds << doublings, maxPollIntervalNanoseconds)
    }

    /// Stops polling. The first load is the exception: it can be waiting on the member in the sign-in sheet,
    /// and cancelling it closes that sheet. It is one bounded request, so it finishes and the loop then stops
    /// before polling. Closing the conversation (`clear()`) still cancels it at once.
    func stopSyncLoop() {
        if let firstLoadGeneration, firstLoadGeneration == syncLoopGeneration, syncLoopTask != nil {
            syncLoopStopRequested = true
            return
        }
        syncLoopTask?.cancel()
        syncLoopTask = nil
    }

    /// "Try again", "Open messages" and the header refresh: the member asks, so the sign-in sheet may open.
    /// Never starts a second load while one is in flight or about to start.
    func reload() {
        guard !fence.isInvalidated, isForeground, !isSyncing else { return }
        // A first load that is about to start reports by itself.
        if roomId == nil, syncLoopTask != nil { return }
        // A loaded channel's loop is only waiting between updates: restart it so it updates now, at the normal pace.
        syncLoopTask?.cancel()
        syncLoopTask = nil
        consecutiveRefreshFailures = 0
        if roomId == nil { loadFailed = false }
        startSyncLoop(memberTapped: true)
    }

    /// Loads the channel. Returns whether it loaded; a load already in flight is not repeated.
    /// `allowsInteractiveFallback` is this load's alone: the member's tap that started it.
    @discardableResult
    func bootstrap(allowsInteractiveFallback: Bool = false) async -> Bool {
        guard !fence.isInvalidated, isForeground, !isSyncing else { return false }
        guard let transport else {
            loadFailed = true
            return false
        }
        isSyncing = true
        loadFailed = false
        defer { isSyncing = false }
        do {
            let bootstrapped: (roomId: String, initialBatch: MatrixSyncBatch)
            if let dmRoomId = scope.directRoomId {
                bootstrapped = try await transport.bootstrapDirectRoom(
                    roomId: dmRoomId,
                    allowsInteractiveFallback: allowsInteractiveFallback
                )
            } else {
                bootstrapped = try await transport.bootstrapRoom(
                    organisationId: scope.organisationId,
                    channelId: scope.channelId,
                    allowsInteractiveFallback: allowsInteractiveFallback
                )
            }
            guard !fence.isInvalidated, !Task.isCancelled else { return false }
            if reducer.ownUserId != transport.ownUserId {
                reducer = MatrixTimelineReducer(ownUserId: transport.ownUserId)
            }
            onAuthenticatedSync(bootstrapped.roomId, bootstrapped.initialBatch)
            guard !fence.isInvalidated else { return false }
            roomId = bootstrapped.roomId
            plaintextAllowed = isConfidential == false && bootstrapped.initialBatch.plaintextAllowedRooms.contains(bootstrapped.roomId)
            sinceToken = bootstrapped.initialBatch.nextBatch
            // Failed messages from an earlier visit, in the order written (the reducer may have just been rebuilt
            // for the loaded account, so they are taken from the store, not from the timeline).
            let stored = failedSends.sends(organisationId: scope.organisationId, channelId: scope.channelId)
            for send in stored where outbounds[send.transactionId] == nil {
                outbounds[send.transactionId] = send
            }
            let delta = bootstrapped.initialBatch.roomDeltas[bootstrapped.roomId]
            let events = Self.keepingOwnTransactionIds(
                delta?.events ?? bootstrapped.initialBatch.roomEvents[bootstrapped.roomId] ?? [],
                ownUserId: reducer.ownUserId
            )
            applyFromServer(events, setAside: stored.map { (transactionId: $0.transactionId, status: .failed) }) {
                if let delta {
                    reducer.applySyncDelta(MatrixRoomSyncDelta(events: events, limited: delta.limited,
                                                               prevBatch: delta.prevBatch))
                } else {
                    reducer.applyEvents(events)
                }
            }
            connectionLost = false
            lastFailure = nil
            accessEnded = false
            consecutiveRefreshFailures = 0
            return true
        } catch {
            guard !fence.isInvalidated, !Task.isCancelled else { return false }
            onTransportFailure(error)
            lastFailure = error
            if error == .accessEnded { accessEnded = true }
            loadFailed = true
            return false
        }
    }

    /// One live update of a loaded channel. Returns whether it succeeded; an update or load already in flight
    /// is not repeated, and a channel that never loaded is left to its loop.
    @discardableResult
    func refreshSync(allowsSignInPrompt: Bool = false, allowsInteractiveFallback: Bool = false) async -> Bool {
        guard !fence.isInvalidated, isForeground, !isSyncing,
              let transport, let currentRoomId = roomId else { return false }
        isSyncing = true
        defer { isSyncing = false }
        do throws(MatrixClientFailure) {
            let batch = try await transport.syncRoom(
                roomId: currentRoomId,
                since: requiresFullSync ? nil : sinceToken,
                allowsSignInPrompt: allowsSignInPrompt,
                allowsInteractiveFallback: allowsSignInPrompt && allowsInteractiveFallback
            )
            guard !fence.isInvalidated, !Task.isCancelled else { return false }
            onAuthenticatedSync(currentRoomId, batch)
            guard !fence.isInvalidated else { return false }
            plaintextAllowed = isConfidential == false && batch.plaintextAllowedRooms.contains(currentRoomId)
            requiresFullSync = false
            sinceToken = batch.nextBatch
            if let delta = batch.roomDeltas[currentRoomId] {
                var backfilled: [MatrixRawTimelineEvent] = []
                if delta.limited, let prevBatch = delta.prevBatch, !prevBatch.isEmpty {
                    do {
                        // Same sign-in policy as the update itself: a poll never opens the sign-in sheet.
                        backfilled = try await transport.backfillRoomMessages(
                            roomId: currentRoomId,
                            fromToken: prevBatch,
                            limit: MatrixRoomClient.syncTimelineLimit,
                            allowsSignInPrompt: allowsSignInPrompt
                        )
                    } catch let failure where failure == .unauthorized || failure == .accessEnded
                                || failure == .interactionRequired {
                        // The session could not be renewed, this homeserver ended the member's access, or only
                        // the member's tap can renew it: the update failed, as a refused sync does, and says why.
                        throw failure
                    } catch {
                        guard !fence.isInvalidated, !Task.isCancelled else { return false }
                        onTransportFailure(error)
                    }
                    guard !fence.isInvalidated, !Task.isCancelled else { return false }
                }
                if delta.limited || !delta.events.isEmpty {
                    if backfilled.contains(where: {
                        $0.type == "m.room.encrypted" || $0.type == "m.room.encryption"
                            || $0.type == "io.kodera.room.confidential" || $0.type == "io.kodera.room.security"
                    }) {
                        var encryptedBatch = MatrixSyncBatch(nextBatch: batch.nextBatch, roomEvents: [currentRoomId: backfilled])
                        encryptedBatch.encryptedRooms = [currentRoomId]
                        if let algo = backfilled.compactMap(\.encryptionAlgorithm).first {
                            encryptedBatch.roomEncryptionAlgorithms[currentRoomId] = algo
                        }
                        onAuthenticatedSync(currentRoomId, encryptedBatch)
                        guard !fence.isInvalidated else { return false }
                    }
                    let events = Self.keepingOwnTransactionIds(delta.events, ownUserId: reducer.ownUserId)
                    let backfill = Self.keepingOwnTransactionIds(backfilled, ownUserId: reducer.ownUserId)
                    applyFromServer(backfill + events) {
                        reducer.applySyncDelta(
                            MatrixRoomSyncDelta(events: events, limited: delta.limited, prevBatch: delta.prevBatch),
                            backfilledEvents: backfill
                        )
                    }
                }
            }
            connectionLost = false
            lastFailure = nil
            accessEnded = false
            consecutiveRefreshFailures = 0
            return true
        } catch {
            guard !fence.isInvalidated, !Task.isCancelled else { return false }
            onTransportFailure(error)
            // A poll cannot open the sheet and reports `.unauthorized`: "Open messages" stays offered until an
            // update succeeds or fails for another reason.
            if !(error == .unauthorized && !allowsSignInPrompt && lastFailure == .interactionRequired) {
                lastFailure = error
            }
            if error == .accessEnded { accessEnded = true }
            plaintextAllowed = false
            requiresFullSync = true
            connectionLost = true
            consecutiveRefreshFailures = min(consecutiveRefreshFailures + 1, 8)
            return false
        }
    }

    func selectReplyTarget(_ message: MatrixTimelineMessage) {
        guard !message.isRedacted else { return }
        activeReplyTarget = message
    }

    func clearReplyTarget() {
        activeReplyTarget = nil
    }

    func stageAttachment(_ payload: AttachmentUploadPayload) {
        guard isConfidential == false, transport == nil || plaintextAllowed else { return }
        guard stagedAttachments.count < AttachmentMetadataRef.maxRefsPerMessage else { return }
        stagedAttachments.append(payload)
    }

    func removeStagedAttachment(at index: Int) {
        guard stagedAttachments.indices.contains(index) else { return }
        stagedAttachments.remove(at: index)
    }

    /// Cancels strictly an in-flight, uncompleted upload transaction on the MainActor.
    /// Marks the transaction cancelled synchronously, cancels its task, removes active tracking,
    /// clears its optimistic sending row, and fires best-effort DELETE for its uncompleted ticket.
    func cancelInFlightUpload(transactionId: String? = nil) {
        guard !fence.isInvalidated,
              let targetTxn = transactionId ?? activeUploadTransactionIds.last else { return }
        cancelledUploadTransactions.insert(targetTxn)
        let boxTicket = activeUploadStepBoxes.removeValue(forKey: targetTxn)?.markCancelled()
        let mapTicket = activeUploadTickets.removeValue(forKey: targetTxn)
        let cancelUpload = activeUploadCancels.removeValue(forKey: targetTxn)
        activeUploadTransactionIds.removeAll { $0 == targetTxn }
        cancelUpload?()

        // Remove the cancelled optimistic sending entry cleanly so it neither sends nor lingers.
        reducer.markOptimisticFailed(transactionId: targetTxn)
        _ = reducer.removeFailedOptimistic(transactionId: targetTxn)
        outbounds.removeValue(forKey: targetTxn)
        failedSends.remove(transactionId: targetTxn, organisationId: scope.organisationId, channelId: scope.channelId)
        publishTimeline()

        if let ticketId = boxTicket ?? mapTicket, let transport {
            let orgId = scope.organisationId
            launchFencedTask {
                try? await transport.cancelAttachmentUpload(organisationId: orgId, attachmentId: ticketId)
            }
        }
    }

    /// Resolves short-lived download metadata for an ordinary attachment in this conversation.
    func resolveAttachmentDownload(attachmentId: String) async throws -> AttachmentDownloadResolution {
        guard !fence.isInvalidated, isConfidential == false, let transport else {
            throw MatrixClientFailure.plaintextForbidden
        }
        return try await transport.resolveAttachmentDownload(
            organisationId: scope.organisationId,
            attachmentId: attachmentId
        )
    }

    /// Downloads bounded, SHA-256-verified ordinary attachment bytes.
    func downloadAttachmentBytes(
        resolution: AttachmentDownloadResolution,
        expectedSha256: String? = nil,
        expectedSizeBytes: Int? = nil
    ) async throws -> Data {
        guard !fence.isInvalidated, isConfidential == false, let transport else {
            throw MatrixClientFailure.plaintextForbidden
        }
        return try await transport.downloadAttachmentBytes(
            resolution: resolution,
            expectedSha256: expectedSha256,
            expectedSizeBytes: expectedSizeBytes
        )
    }

    /// Client-side search across currently loaded messages in this conversation (`B7`).
    func searchLoadedMessages(query: String) -> MessageSearchResult {
        let searchable = messages.map { message in
            SearchableMessage(
                id: message.key,
                eventId: message.eventId,
                body: message.body,
                senderDisplayName: message.senderDisplayName,
                attachmentFilenames: message.attachments.map(\.filename),
                originServerTs: message.originServerTs,
                isRedacted: message.isRedacted
            )
        }
        return MessageSearchMatcher.searchMessages(searchable, query: query)
    }

    func sendComposerMessage() async {
        guard canSend,
              let mintedTxn = (try? UuidV7Identifier.mint())?.description else {
            return
        }
        let outgoingBody = composerText
        let replyEventId = activeReplyTarget?.eventId
        let outgoingAttachments = stagedAttachments

        composerText = ""
        activeReplyTarget = nil
        stagedAttachments = []

        let optimisticRefs: [AttachmentMetadataRef] = outgoingAttachments.compactMap { item in
            guard let placeholderId = (try? UuidV7Identifier.mint())?.description else { return nil }
            return try? AttachmentMetadataRef(
                id: placeholderId,
                filename: item.filename,
                contentType: item.contentType,
                sizeBytes: item.data.count
            )
        }

        let nowMs = Int64(Date().timeIntervalSince1970 * 1000.0)
        _ = reducer.enqueueOptimisticSend(
            transactionId: mintedTxn,
            body: outgoingBody,
            replyToEventId: replyEventId,
            attachments: optimisticRefs,
            nowMs: nowMs
        )
        publishTimeline()
        localSendScrollRevision &+= 1
        outbounds[mintedTxn] = FailedSend(
            transactionId: mintedTxn,
            senderUserId: reducer.ownUserId,
            roomId: roomId,
            body: outgoingBody,
            replyToEventId: replyEventId,
            shownAttachments: optimisticRefs,
            stagedPayloads: outgoingAttachments,
            uploadedRefs: [],
            writtenAtMs: nowMs
        )

        await performOutboundSend(
            transactionId: mintedTxn,
            body: outgoingBody,
            replyToEventId: replyEventId,
            stagedPayloads: outgoingAttachments,
            uploadedRefs: []
        )
    }

    func retryFailedMessage(transactionId: String) async {
        // Never to another room than the one it was written for (see `canRetrySend(transactionId:)`).
        guard canRetrySend(transactionId: transactionId), let failed = outbounds[transactionId],
              reducer.removeFailedOptimistic(transactionId: transactionId) else {
            return
        }
        // Tried again, it moves to the end of the timeline, after what arrived since it was written, with the
        // same key.
        cancelledUploadTransactions.remove(transactionId)
        putBack(failed, as: .sending)
        publishTimeline()
        localSendScrollRevision &+= 1
        await performOutboundSend(
            transactionId: transactionId,
            body: failed.body,
            replyToEventId: failed.replyToEventId,
            stagedPayloads: failed.stagedPayloads,
            uploadedRefs: failed.uploadedRefs
        )
    }

    /// Delete on a failed message: it was never sent and nobody else saw it, so it goes at once, without a
    /// confirmation, from the timeline and from the session's store.
    func deleteFailedMessage(transactionId: String) {
        guard canDeleteFailedSend, reducer.removeFailedOptimistic(transactionId: transactionId) else { return }
        outbounds.removeValue(forKey: transactionId)
        failedSends.remove(transactionId: transactionId, organisationId: scope.organisationId, channelId: scope.channelId)
        publishTimeline()
        announce("conversation.failed.deleted")
    }

    func toggleReaction(on message: MatrixTimelineMessage, emojiKey: String) async {
        guard isConfidential == false, transport == nil || plaintextAllowed, !fence.isInvalidated,
              Self.canReact(to: message),
              let liveTargetEventId = message.eventId,
              ReactionKeyValidator.isValid(emojiKey) else {
            return
        }
        let existing = message.reactions.first(where: { $0.key == emojiKey })

        if let transport, let currentRoomId = roomId {
            guard let txnId = (try? UuidV7Identifier.mint())?.description else { return }
            do {
                if let existing, existing.isSelectedByMe, let myReactionId = existing.myReactionEventId {
                    let redactionId = try await transport.redactEvent(
                        roomId: currentRoomId,
                        transactionId: txnId,
                        targetEventId: myReactionId
                    )
                    guard !fence.isInvalidated, !Task.isCancelled else { return }
                    reducer.applyEvents([
                        MatrixRawTimelineEvent(
                            type: "m.room.redaction",
                            eventId: redactionId,
                            sender: transport.ownUserId,
                            originServerTs: Int64(Date().timeIntervalSince1970 * 1000.0),
                            redactsEventId: myReactionId
                        )
                    ])
                } else {
                    let reactionEventId = try await transport.sendReaction(
                        roomId: currentRoomId,
                        transactionId: txnId,
                        targetEventId: liveTargetEventId,
                        emojiKey: emojiKey
                    )
                    guard !fence.isInvalidated, !Task.isCancelled else { return }
                    reducer.applyEvents([
                        MatrixRawTimelineEvent(
                            type: "m.reaction",
                            eventId: reactionEventId,
                            sender: transport.ownUserId,
                            originServerTs: Int64(Date().timeIntervalSince1970 * 1000.0),
                            relationType: "m.annotation",
                            relatesToEventId: liveTargetEventId,
                            reactionKey: emojiKey
                        )
                    ])
                }
                publishTimeline()
            } catch {
                guard !fence.isInvalidated, !Task.isCancelled else { return }
                // A reaction that did not go through simply does not appear; the channel itself is fine.
                onTransportFailure(error)
            }
            return
        }

        // Local reaction state on an already-confirmed message when operating without a live Matrix transport.
        localReactionCounter += 1
        if let existing, existing.isSelectedByMe, let myReactionId = existing.myReactionEventId {
            reducer.applyEvents([
                MatrixRawTimelineEvent(
                    type: "m.room.redaction",
                    eventId: "$localRedact_\(localReactionCounter)",
                    sender: reducer.ownUserId,
                    originServerTs: Int64(Date().timeIntervalSince1970 * 1000.0),
                    redactsEventId: myReactionId
                )
            ])
        } else {
            reducer.applyEvents([
                MatrixRawTimelineEvent(
                    type: "m.reaction",
                    eventId: "$localReact_\(localReactionCounter)",
                    sender: reducer.ownUserId,
                    originServerTs: Int64(Date().timeIntervalSince1970 * 1000.0),
                    relationType: "m.annotation",
                    relatesToEventId: liveTargetEventId,
                    reactionKey: emojiKey
                )
            ])
        }
        publishTimeline()
        onMessagesChanged()
    }

    func ingestExternalEvents(_ events: [MatrixRawTimelineEvent]) {
        guard !fence.isInvalidated else { return }
        let events = Self.keepingOwnTransactionIds(events, ownUserId: reducer.ownUserId)
        applyFromServer(events) { reducer.applyEvents(events) }
    }

    /// Closes the conversation. Failed sends stay in the session's store; a send still on its way is kept there as
    /// failed, because its outcome is no longer known here (Try again reuses its transaction id). When the session
    /// itself ended, its fence is already invalidated and nothing is written.
    func clear() {
        if !fence.isInvalidated {
            for message in reducer.messages where message.deliveryStatus == .sending {
                guard let transactionId = message.transactionId, let pending = outbounds[transactionId] else { continue }
                failedSends.record(pending, organisationId: scope.organisationId, channelId: scope.channelId)
            }
        }
        fence.invalidate()
        failedSends.stopObserving(acceptedObservation)
        acceptedObservation = nil
        syncLoopTask?.cancel()
        syncLoopTask = nil
        syncLoopStopRequested = false
        firstLoadGeneration = nil
        for (_, task) in actionTasks {
            task.cancel()
        }
        actionTasks.removeAll()
        reducer.clear()
        messages = []
        composerText = ""
        activeReplyTarget = nil
        stagedAttachments = []
        for (_, cancelUpload) in activeUploadCancels {
            cancelUpload()
        }
        activeUploadCancels.removeAll()
        for (_, box) in activeUploadStepBoxes {
            _ = box.markCancelled()
        }
        activeUploadStepBoxes.removeAll()
        activeUploadTickets.removeAll()
        activeUploadTransactionIds = []
        cancelledUploadTransactions.removeAll()
        outbounds.removeAll()
        roomId = nil
        sinceToken = nil
        loadFailed = false
        connectionLost = false
        lastFailure = nil
        accessEnded = false
        consecutiveRefreshFailures = 0
    }

    static func shareableText(for message: MatrixTimelineMessage, channelName: String) -> String {
        if message.isRedacted { return "#\(channelName)" }
        let attachmentSummary = AttachmentMetadataRef.fallbackBody(for: message.attachments)
        if !message.body.isEmpty && !attachmentSummary.isEmpty {
            return "#\(channelName) — \(message.senderDisplayName): \(message.body)\n\(attachmentSummary)"
        }
        if !message.body.isEmpty {
            return "#\(channelName) — \(message.senderDisplayName): \(message.body)"
        }
        return "#\(channelName) — \(message.senderDisplayName): \(attachmentSummary)"
    }

    private func performOutboundSend(
        transactionId: String,
        body: String,
        replyToEventId: String?,
        stagedPayloads: [AttachmentUploadPayload],
        uploadedRefs: [AttachmentMetadataRef]
    ) async {
        guard isConfidential == false, transport == nil || plaintextAllowed, !fence.isInvalidated else { return }
        guard let transport, let currentRoomId = roomId else {
            recordFailedSend(transactionId: transactionId, stagedPayloads: stagedPayloads, uploadedRefs: uploadedRefs)
            reducer.markOptimisticFailed(transactionId: transactionId)
            publishTimeline()
            return
        }

        var completedRefs = uploadedRefs
        var remainingPayloads = stagedPayloads

        if !remainingPayloads.isEmpty {
            enum UploadStepOutcome {
                case succeeded([AttachmentMetadataRef], [AttachmentUploadPayload])
                case failed(MatrixClientFailure, [AttachmentMetadataRef], [AttachmentUploadPayload])
                case cancelled
            }
            let uploadTask = Task<UploadStepOutcome, Never> { @MainActor [weak self] in
                guard let self else { return .cancelled }
                var localCompleted = completedRefs
                var localRemaining = remainingPayloads
                do throws(MatrixClientFailure) {
                    while !localRemaining.isEmpty {
                        guard !self.fence.isInvalidated,
                              !Task.isCancelled,
                              !self.cancelledUploadTransactions.contains(transactionId) else {
                            return .cancelled
                        }
                        let nextPayload = localRemaining[0]
                        let stepBox = UploadTicketState()
                        self.activeUploadStepBoxes[transactionId] = stepBox
                        let orgId = self.scope.organisationId
                        let onTicket: @Sendable (String) -> Void = { [weak self] ticketId in
                            switch stepBox.recordTicket(ticketId) {
                            case .alreadyClosed:
                                return
                            case let .cancelImmediately(cancelledTicketId):
                                Task { @MainActor [weak self] in
                                    guard let self, !self.fence.isInvalidated else { return }
                                    self.launchFencedTask {
                                        try? await transport.cancelAttachmentUpload(
                                            organisationId: orgId,
                                            attachmentId: cancelledTicketId
                                        )
                                    }
                                }
                            case .recorded:
                                Task { @MainActor [weak self] in
                                    guard let self,
                                          !self.fence.isInvalidated,
                                          !self.cancelledUploadTransactions.contains(transactionId),
                                          self.activeUploadStepBoxes[transactionId] === stepBox else { return }
                                    self.activeUploadTickets[transactionId] = ticketId
                                }
                            }
                        }
                        let ref: AttachmentMetadataRef
                        if let dmRoomId = self.scope.directRoomId {
                            ref = try await transport.uploadRoomAttachment(
                                organisationId: orgId,
                                roomId: dmRoomId,
                                payload: nextPayload,
                                onTicketCreated: onTicket
                            )
                        } else {
                            ref = try await transport.uploadAttachment(
                                organisationId: orgId,
                                channelId: self.scope.channelId,
                                payload: nextPayload,
                                onTicketCreated: onTicket
                            )
                        }
                        let stillEligible = stepBox.closeIfNotCancelled()
                        if self.activeUploadStepBoxes[transactionId] === stepBox {
                            self.activeUploadStepBoxes.removeValue(forKey: transactionId)
                        }
                        self.activeUploadTickets.removeValue(forKey: transactionId)
                        guard stillEligible,
                              !self.cancelledUploadTransactions.contains(transactionId),
                              !Task.isCancelled,
                              !self.fence.isInvalidated else {
                            return .cancelled
                        }
                        localCompleted.append(ref)
                        localRemaining.removeFirst()
                        // Kept as it goes: if the channel closes before the send ends, Try again does not upload it again.
                        self.updateOutbound(transactionId, stagedPayloads: localRemaining, uploadedRefs: localCompleted)
                    }
                    return .succeeded(localCompleted, localRemaining)
                } catch {
                    if let box = self.activeUploadStepBoxes.removeValue(forKey: transactionId) {
                        _ = box.closeIfNotCancelled()
                    }
                    self.activeUploadTickets.removeValue(forKey: transactionId)
                    return .failed(error, localCompleted, localRemaining)
                }
            }
            activeUploadCancels[transactionId] = { uploadTask.cancel() }
            if !activeUploadTransactionIds.contains(transactionId) {
                activeUploadTransactionIds.append(transactionId)
            }
            let uploadOutcome = await withTaskCancellationHandler {
                await uploadTask.value
            } onCancel: {
                uploadTask.cancel()
            }
            // Atomically close cancellation eligibility on MainActor BEFORE calling `sendMessage`.
            activeUploadCancels.removeValue(forKey: transactionId)
            activeUploadStepBoxes.removeValue(forKey: transactionId)
            activeUploadTickets.removeValue(forKey: transactionId)
            activeUploadTransactionIds.removeAll { $0 == transactionId }

            guard !fence.isInvalidated,
                  !Task.isCancelled,
                  !cancelledUploadTransactions.contains(transactionId) else {
                return
            }
            switch uploadOutcome {
            case let .succeeded(doneRefs, doneRemaining):
                completedRefs = doneRefs
                remainingPayloads = doneRemaining
            case let .failed(uploadError, doneRefs, doneRemaining):
                guard !fence.isInvalidated,
                      !Task.isCancelled,
                      !cancelledUploadTransactions.contains(transactionId) else { return }
                onTransportFailure(uploadError)
                // Preserve already-completed refs so retrying multi-attachment sends never re-uploads completed items.
                recordFailedSend(transactionId: transactionId, stagedPayloads: doneRemaining, uploadedRefs: doneRefs)
                reducer.markOptimisticFailed(transactionId: transactionId)
                publishTimeline()
                return
            case .cancelled:
                return
            }
        }

        do {
            guard !fence.isInvalidated,
                  !Task.isCancelled,
                  !cancelledUploadTransactions.contains(transactionId) else { return }
            let eventId = try await transport.sendMessage(
                roomId: currentRoomId,
                transactionId: transactionId,
                body: body,
                replyToEventId: replyToEventId,
                attachments: completedRefs
            )
            // The server has it. This comes before the check below: closing the channel while the answer was on
            // its way kept the send as failed, and that entry must go even though this conversation is closed; a
            // conversation reopened on the channel meanwhile is told, and shows it as sent. The store belongs to
            // the session, and is already empty and closed if the session ended.
            failedSends.accepted(transactionId: transactionId, eventId: eventId,
                                 organisationId: scope.organisationId, channelId: scope.channelId)
            guard !fence.isInvalidated, !Task.isCancelled else { return }
            outbounds.removeValue(forKey: transactionId)
            reducer.acknowledgeOptimisticSend(transactionId: transactionId, eventId: eventId)
            // Sent, it joins the channel's history; messages still unsent stay after it.
            applyFromServer([]) {}
        } catch {
            guard !fence.isInvalidated,
                  !Task.isCancelled,
                  !cancelledUploadTransactions.contains(transactionId) else { return }
            onTransportFailure(error)
            recordFailedSend(transactionId: transactionId, stagedPayloads: remainingPayloads, uploadedRefs: completedRefs)
            // The failure shows on the message row ("Not sent", Try again, Delete), never as a channel status.
            reducer.markOptimisticFailed(transactionId: transactionId)
            publishTimeline()
        }
    }

    /// Keeps a failed send, here for Try again and in the session's store for the next visit.
    private func recordFailedSend(
        transactionId: String,
        stagedPayloads: [AttachmentUploadPayload],
        uploadedRefs: [AttachmentMetadataRef]
    ) {
        guard let failed = updateOutbound(transactionId, stagedPayloads: stagedPayloads, uploadedRefs: uploadedRefs)
        else { return }
        failedSends.record(failed, organisationId: scope.organisationId, channelId: scope.channelId)
    }

    /// Notes which attachments of a send are uploaded and which are still to upload.
    @discardableResult
    private func updateOutbound(
        _ transactionId: String,
        stagedPayloads: [AttachmentUploadPayload],
        uploadedRefs: [AttachmentMetadataRef]
    ) -> FailedSend? {
        guard let written = outbounds[transactionId] else { return nil }
        let updated = FailedSend(
            transactionId: transactionId,
            senderUserId: written.senderUserId,
            roomId: written.roomId,
            body: written.body,
            replyToEventId: written.replyToEventId,
            shownAttachments: written.shownAttachments,
            stagedPayloads: stagedPayloads,
            uploadedRefs: uploadedRefs,
            writtenAtMs: written.writtenAtMs
        )
        outbounds[transactionId] = updated
        return updated
    }

    /// Messages not confirmed yet (sending or failed), as the timeline shows them from top to bottom.
    private var unsentRows: [(transactionId: String, status: MatrixDeliveryStatus)] {
        reducer.messages.compactMap { message in
            guard message.eventId == nil, message.deliveryStatus != .sent,
                  let transactionId = message.transactionId, outbounds[transactionId] != nil else { return nil }
            return (transactionId, message.deliveryStatus)
        }
    }

    /// Applies what the server sent with the unsent messages set aside, then puts them back at the end of the
    /// timeline in the same order. So unsent messages always come after the channel's history, new messages never
    /// push one out of the timeline, and none is left above messages that arrived after it.
    ///
    /// An unsent message the server sent back (same transaction id, from the account that is loaded) was
    /// received: it takes its place in the channel's order as a sent message and leaves the store. An echo from
    /// anybody else settles nothing (`keepingOwnTransactionIds` has already removed its transaction id). An entry
    /// written by another account than the loaded one is dropped: it is never shown or sent here.
    private func applyFromServer(
        _ events: [MatrixRawTimelineEvent],
        setAside unsent: [(transactionId: String, status: MatrixDeliveryStatus)]? = nil,
        apply: () -> Void
    ) {
        let unsent = unsent ?? unsentRows
        let ownUserId = reducer.ownUserId
        let received = Set(events.compactMap { event -> String? in
            guard event.type == "m.room.message", event.relationType != "m.replace", event.sender == ownUserId else {
                return nil
            }
            return event.transactionId
        })
        for row in unsent {
            // Only a failed row can be taken out. A sending one is marked failed for this instant: nothing awaits
            // until it is back, so its send sees it as sending throughout.
            if row.status == .sending { reducer.markOptimisticFailed(transactionId: row.transactionId) }
            reducer.removeFailedOptimistic(transactionId: row.transactionId)
        }
        apply()
        for row in unsent {
            guard let send = outbounds[row.transactionId] else { continue }
            if received.contains(row.transactionId) || send.senderUserId != ownUserId {
                outbounds.removeValue(forKey: row.transactionId)
                failedSends.remove(transactionId: row.transactionId, organisationId: scope.organisationId,
                                   channelId: scope.channelId)
                continue
            }
            putBack(send, as: row.status)
        }
        publishTimeline()
        onMessagesChanged()
    }

    /// Puts an unsent message at the end of the timeline, with its key, reply target and attachments.
    private func putBack(_ send: FailedSend, as status: MatrixDeliveryStatus) {
        reducer.enqueueOptimisticSend(
            transactionId: send.transactionId,
            body: send.body,
            replyToEventId: send.replyToEventId,
            attachments: send.shownAttachments,
            nowMs: send.writtenAtMs
        )
        if status == .failed { reducer.markOptimisticFailed(transactionId: send.transactionId) }
    }

    /// Messages from the server, with a transaction id kept only on the loaded account's own messages. A
    /// transaction id belongs to its sender: another member's message must never be taken for one of ours.
    static func keepingOwnTransactionIds(_ events: [MatrixRawTimelineEvent], ownUserId: String) -> [MatrixRawTimelineEvent] {
        events.map { event in
            guard event.transactionId != nil, event.sender != ownUserId else { return event }
            return MatrixRawTimelineEvent(
                type: event.type, eventId: event.eventId, sender: event.sender, originServerTs: event.originServerTs,
                msgtype: event.msgtype, body: event.body, newContentBody: event.newContentBody,
                relationType: event.relationType, relatesToEventId: event.relatesToEventId,
                reactionKey: event.reactionKey, replyToEventId: event.replyToEventId,
                redactsEventId: event.redactsEventId, transactionId: nil,
                isRedactedUnsigned: event.isRedactedUnsigned, attachments: event.attachments,
                callId: event.callId, callPartyId: event.callPartyId
            )
        }
    }
}

/// Interactive *Dark Precision* native channel conversation view (`LazyVStack`, `60/120 Hz`,
/// swipe-to-reply + haptic feedback, `>= 44pt` reaction pills, `PhotosPicker`, and `ShareLink`).
@MainActor
struct ChannelConversationView: View {
    @ObservedObject var model: ChannelConversationModel
    let onBack: () -> Void
    var liveCanInvite: Bool = false
    var onOpenInvite: (() -> Void)? = nil
    var initialHighlightEventId: String? = nil

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.kodera) private var kodera
    @Environment(\.displayScale) private var displayScale
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.locale) private var locale
    @Environment(\.calendar) private var calendar
    @Environment(\.timeZone) private var timeZone
    @State private var selectedPhotos: [PhotosPickerItem] = []
    @State private var jumpState = ConversationJumpState()
    @State private var lastObservedLocalSendRevision = 0
    @State private var isTopicExpanded = false
    @State private var isProgrammaticBottomScroll = false
    @State private var isBottomSentinelVisible = false
    @FocusState private var composerFocused: Bool
    @State private var lastObservedKeys: [String] = []
    @State private var actionMessageKey: String?
    @State private var copiedFromSheet = false
    @State private var copyToastID: UUID?
    @State private var isSearchVisible = false
    @State private var searchQuery = ""
    @State private var pendingScrollTargetKey: String?
    @State private var highlightedMessageKey: String?
    @State private var previewingAttachment: AttachmentMetadataRef?
    /// VoiceOver focus on the timeline state, moved there after "Try again" so focus is not lost when the
    /// button it was on goes away.
    @AccessibilityFocusState private var focusedTimelineState: ChannelConversationModel.TimelinePlaceholder?
    @State private var retryRequested = false

    static func timelineSpring(reduceMotion: Bool) -> Animation? {
        guard !reduceMotion else { return nil }
        return .spring(
            response: KoderaTokens.Motion.snappy.response,
            dampingFraction: KoderaTokens.Motion.snappy.dampingRatio
        )
    }

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    var body: some View {
        let actionMessage = actionMessageKey.flatMap { key in
            model.messages.first { $0.key == key && !$0.isRedacted && $0.deliveryStatus != .failed }
        }
        return VStack(spacing: 0) {
            conversationHeader
            palette.borderSoft.frame(height: kodera.metrics.hairline(displayScale: displayScale))
            if model.isConfidential != false {
                ConfidentialUnavailableFallbackView()
            } else {
                timelineSection
                palette.borderSoft.frame(height: kodera.metrics.hairline(displayScale: displayScale))
                composerSection
            }
        }
        .font(NativeTypography.body)
        .foregroundStyle(palette.ink)
        .background(palette.page.ignoresSafeArea())
        .tint(palette.action)
        .sheet(isPresented: Binding(
            get: { actionMessage != nil },
            set: { if !$0 { actionMessageKey = nil } }
        ), onDismiss: {
            actionMessageKey = nil
            if copiedFromSheet {
                copiedFromSheet = false
                withAnimation(Self.timelineSpring(reduceMotion: reduceMotion)) { copyToastID = UUID() }
            }
        }) {
            if let message = actionMessage {
                MessageActionSheet(
                    message: message, channelName: model.scope.channelName,
                    canReact: ChannelConversationModel.canReact(to: message) && model.canCompose,
                    onSelectEmoji: { toggleReaction($0, on: message) },
                    onReply: ChannelConversationModel.canReply(to: message) ? { model.selectReplyTarget(message) } : nil,
                    onCopyText: MessageActionSheet.copyAction(for: message) { copiedFromSheet = true },
                    onDismiss: { actionMessageKey = nil }
                )
            }
        }
        .sheet(item: $previewingAttachment) { attachment in
            AttachmentPreviewSheet(
                attachment: attachment,
                resolve: { try await model.resolveAttachmentDownload(attachmentId: attachment.id) },
                download: { resolution in
                    try await model.downloadAttachmentBytes(
                        resolution: resolution,
                        expectedSizeBytes: attachment.sizeBytes
                    )
                },
                onDismiss: { previewingAttachment = nil }
            )
            .kSheetChrome(detents: [.medium, .large])
        }
        .onAppear {
            if model.isConfidential == false {
                model.startSyncLoop()
            }
            if let eventId = initialHighlightEventId,
               let match = model.messages.first(where: { $0.eventId == eventId }) {
                pendingScrollTargetKey = match.key
                highlightedMessageKey = match.key
            }
        }
        .onDisappear {
            model.stopSyncLoop()
        }
        .onChange(of: model.timelinePlaceholder) { placeholder in
            announceTimelineState(placeholder)
        }
        // The exact notice the status line shows (or its "Open messages"), never a fixed connection-loss text.
        .onChange(of: model.connectionAnnouncementKey) { key in
            guard let key else { return }
            UIAccessibility.post(notification: .announcement, argument: NSLocalizedString(key, comment: ""))
        }
        .onChange(of: selectedPhotos) { newItems in
            guard !newItems.isEmpty else { return }
            model.launchFencedTask {
                await loadSelectedPhotos(newItems)
                selectedPhotos = []
            }
        }
    }

    private var conversationHeader: some View {
        let actionKey = model.hasLoaded ? model.channelStatusActionKey : nil
        let statusKey = model.channelStatusKey
        let showsStandaloneAction = actionKey != nil && statusKey == nil
        return VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            HStack(spacing: KoderaTokens.Space.s2) {
                KIconButton(.back, accessibilityLabel: Text("conversation.back"), action: onBack)
                if dynamicTypeSize.isAccessibilitySize {
                    Spacer(minLength: KoderaTokens.Space.s2)
                } else {
                    channelHeading
                }
                if model.hasLoaded {
                    if model.isConfidential == false {
                        KIconButton(
                            .search,
                            accessibilityLabel: Text("search.conversation_action"),
                            isSelected: isSearchVisible
                        ) {
                            isSearchVisible.toggle()
                            if !isSearchVisible { searchQuery = "" }
                        }
                    }
                    if liveCanInvite, !model.scope.isDirectMessage, let onOpenInvite {
                        KIconButton(
                            .personPlus,
                            accessibilityLabel: Text("invite.open_action"),
                            action: onOpenInvite
                        )
                    }
                    if let actionKey, showsStandaloneAction, !dynamicTypeSize.isAccessibilitySize {
                        KButton(Text(LocalizedStringKey(actionKey)), variant: .secondary, size: .sm,
                                isEnabled: !model.isSyncing, action: reloadTimeline)
                    } else if actionKey == nil && !model.accessEnded {
                        KIconButton(.refresh, accessibilityLabel: Text("conversation.sync_refresh"),
                                    isEnabled: !model.isSyncing, action: reloadTimeline)
                    }
                }
            }
            if isSearchVisible, model.isConfidential == false {
                conversationSearchPanel
            }
            if dynamicTypeSize.isAccessibilitySize {
                channelHeading
            }
            if let actionKey, showsStandaloneAction, dynamicTypeSize.isAccessibilitySize {
                KButton(Text(LocalizedStringKey(actionKey)), variant: .secondary, size: .sm,
                        isEnabled: !model.isSyncing, fullWidth: true, action: reloadTimeline)
            }
            if let statusKey {
                let bannerAction: (() -> Void)? = actionKey == nil ? nil : { reloadTimeline() }
                KBanner(
                    Text(LocalizedStringKey(statusKey)),
                    tone: model.connectionLost ? .warn : .info,
                    actionLabel: actionKey.map { Text(LocalizedStringKey($0)) },
                    isActionEnabled: !model.isSyncing,
                    onAction: bannerAction
                )
            }
        }
        .padding(.horizontal, KoderaTokens.Space.s4)
        .padding(.vertical, KoderaTokens.Space.s3)
        .background(palette.surface)
    }

    private var conversationSearchPanel: some View {
        let searchResult = model.searchLoadedMessages(query: searchQuery)
        let foldedCount = MessageSearchMatcher.foldForSearch(searchQuery)
            .trimmingCharacters(in: CharacterSet(charactersIn: " ")).count
        return VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            KTextField(
                text: $searchQuery,
                accessibilityLabel: Text("search.conversation_placeholder"),
                prompt: Text("search.conversation_placeholder"),
                clearLabel: Text("input.clear"),
                onClear: { searchQuery = "" },
                submitLabel: .search,
                focusOnAppear: true
            )
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()

            if foldedCount >= MessageSearchMatcher.minQueryLength {
                if searchResult.matches.isEmpty {
                    Text("search.no_results_title")
                        .koderaTextStyle(.footnote)
                        .foregroundStyle(palette.ink2)
                } else {
                    ScrollView {
                        VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                            ForEach(searchResult.matches) { match in
                                Button {
                                    isSearchVisible = false
                                    pendingScrollTargetKey = match.id
                                    highlightedMessageKey = match.id
                                } label: {
                                    VStack(alignment: .leading, spacing: KoderaTokens.Space.s1 / 2) {
                                        Text(verbatim: match.senderDisplayName)
                                            .koderaTextStyle(.caption)
                                            .foregroundStyle(palette.accentInk)
                                        Text(verbatim: MessageSearchMatcher.excerptOf(match.body))
                                            .koderaTextStyle(.footnote)
                                            .foregroundStyle(palette.ink)
                                            .lineLimit(2)
                                            .multilineTextAlignment(.leading)
                                    }
                                    .padding(KoderaTokens.Space.s2)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                    .kHitTarget()
                                    .background(palette.sunken, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.sm))
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                    .frame(maxHeight: 200)
                }
            }
        }
    }

    private var channelHeading: some View {
        HStack(alignment: .top, spacing: KoderaTokens.Space.s2) {
            KIcon(
                model.isConfidential == true ? .lock : (model.scope.isDirectMessage ? .person : (model.scope.kind == .audio ? .voice : .hash)),
                size: .sm
            )
                .foregroundStyle(palette.ink3)
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                Text(verbatim: model.scope.channelName)
                    .koderaTextStyle(.headline)
                    .foregroundStyle(palette.ink)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
                if !model.scope.channelTopic.isEmpty {
                    Button {
                        withAnimation(Self.timelineSpring(reduceMotion: reduceMotion)) {
                            isTopicExpanded.toggle()
                        }
                    } label: {
                        Text(verbatim: model.scope.channelTopic)
                            .koderaTextStyle(.footnote)
                            .foregroundStyle(palette.ink2)
                            .lineLimit(isTopicExpanded ? nil : (dynamicTypeSize.isAccessibilitySize ? 3 : 2))
                            .multilineTextAlignment(.leading)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(Text(verbatim: model.scope.channelTopic))
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var timelineSection: some View {
        let now = Date()
        var localCalendar = calendar
        localCalendar.timeZone = timeZone
        let items = ConversationTimelineGrouping.buildItems(messages: model.messages, now: now, calendar: localCalendar)
        let acknowledgedKeys = ConversationJumpState.acknowledgedKeys(in: model.messages)
        return ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 0) {
                    if let placeholder = model.timelinePlaceholder {
                        timelinePlaceholder(placeholder)
                    }
                    ForEach(items) { item in
                        switch item {
                        case .daySeparator(_, let bucket):
                            dateSeparator(bucket, now: now, calendar: localCalendar)
                                .padding(.top, KoderaTokens.Space.s3)
                        case .message(let message, let grouped):
                            ConversationMessageRow(
                                message: message,
                                isGroupedContinuation: grouped,
                                canToggleReactions: model.canCompose,
                                canRetrySend: model.canRetrySend(transactionId: message.transactionId),
                                failedSendHint: model.failedSendHint(transactionId: message.transactionId),
                                canDeleteFailedSend: model.canDeleteFailedSend,
                                palette: palette,
                                onReply: {
                                    triggerHapticImpact()
                                    model.selectReplyTarget(message)
                                },
                                onOpenActions: {
                                    triggerHapticImpact()
                                    actionMessageKey = message.key
                                },
                                onSelectEmoji: { toggleReaction($0, on: message) },
                                onRetrySend: { txnId in
                                    model.launchFencedTask { await model.retryFailedMessage(transactionId: txnId) }
                                },
                                onDeleteFailedSend: { txnId in
                                    model.deleteFailedMessage(transactionId: txnId)
                                },
                                isHighlighted: highlightedMessageKey == message.key,
                                onOpenAttachment: (model.isConfidential == false && message.deliveryStatus == .sent && model.hasLiveTransport)
                                    ? { ref in previewingAttachment = ref }
                                    : nil,
                                canCancelUpload: message.deliveryStatus == .sending
                                    && message.transactionId.map { model.activeUploadTransactionIds.contains($0) } == true,
                                onCancelUpload: { txnId in
                                    model.cancelInFlightUpload(transactionId: txnId)
                                }
                            )
                            .padding(.top, grouped ? KoderaTokens.Space.s1 : KoderaTokens.Space.s3)
                            .id(message.key)
                        }
                    }
                    if !model.messages.isEmpty {
                        // Overlap the last row's bottom edge so scrolling to the sentinel reveals it without gap.
                        let hairline = kodera.metrics.hairline(displayScale: displayScale)
                        Color.clear
                            .frame(height: hairline)
                            .padding(.top, -hairline)
                            .id(Self.bottomSentinelID)
                            .accessibilityHidden(true)
                            .onAppear { bottomVisibilityChanged(true) }
                            .onDisappear { bottomVisibilityChanged(false) }
                    }
                }
                .padding(.horizontal, KoderaTokens.Space.s4)
                .padding(.vertical, KoderaTokens.Space.s4)
                .frame(maxWidth: KoderaTokens.Space.shellDocumentMaxWidth)
                .frame(maxWidth: .infinity)
            }
            .scrollDismissesKeyboard(.interactively)
            .onAppear {
                lastObservedKeys = acknowledgedKeys
                lastObservedLocalSendRevision = model.localSendScrollRevision
                if jumpState.isAtBottom, !model.messages.isEmpty {
                    proxy.scrollTo(Self.bottomSentinelID, anchor: .bottom)
                }
            }
            .onChange(of: acknowledgedKeys.last) { latestKey in
                // A previously sending tail can fail in the same update that brings new messages.
                let survivingKeys = Set(acknowledgedKeys)
                let previousTail = lastObservedKeys.last(where: survivingKeys.contains) ?? lastObservedKeys.last
                lastObservedKeys = acknowledgedKeys
                let isLocalSend = model.localSendScrollRevision != lastObservedLocalSendRevision
                guard latestKey != nil, !isLocalSend else { return }
                guard let previousTail else {
                    jumpState = ConversationJumpState()
                    proxy.scrollTo(Self.bottomSentinelID, anchor: .bottom)
                    return
                }
                let appended = ConversationJumpState.appendedAcknowledgedCount(
                    previousLastKey: previousTail, acknowledgedKeys: acknowledgedKeys
                )
                guard appended > 0 else { return }
                jumpState = .reduce(current: jumpState, isNowAtBottom: jumpState.isAtBottom,
                                    newAppendedCount: appended, isOwnMessage: false)
                if jumpState.isAtBottom { scrollToBottom(proxy: proxy) }
            }
            .onChange(of: model.localSendScrollRevision) { revision in
                lastObservedLocalSendRevision = revision
                guard !model.messages.isEmpty else { return }
                jumpState = ConversationJumpState()
                scrollToBottom(proxy: proxy)
            }
            .onChange(of: model.messages.isEmpty) { empty in
                if empty { jumpState = ConversationJumpState() }
            }
            .onChange(of: pendingScrollTargetKey) { targetKey in
                guard let targetKey else { return }
                pendingScrollTargetKey = nil
                withAnimation(Self.timelineSpring(reduceMotion: reduceMotion)) {
                    proxy.scrollTo(targetKey, anchor: .center)
                }
            }
            .onChange(of: model.messages.count) { _ in
                if let eventId = initialHighlightEventId,
                   highlightedMessageKey == nil,
                   let match = model.messages.first(where: { $0.eventId == eventId }) {
                    highlightedMessageKey = match.key
                    proxy.scrollTo(match.key, anchor: .center)
                }
            }
            .overlay(alignment: .bottomTrailing) {
                if jumpState.shouldShowJumpButton, !model.messages.isEmpty {
                    let overlayShadow = KCard<EmptyView>
                        .resolvedElevation(kodera: kodera, colorScheme: colorScheme).overlay.first
                    Button {
                        scrollToBottom(proxy: proxy)
                    } label: {
                        KIcon(.chevronDown)
                            .foregroundStyle(palette.ink)
                            .kHitTarget()
                            .background {
                                if let overlayShadow {
                                    Circle()
                                        .fill(palette.elevated)
                                        .shadow(
                                            color: overlayShadow.color,
                                            radius: overlayShadow.blur / 2,
                                            x: overlayShadow.offsetX,
                                            y: overlayShadow.offsetY
                                        )
                                } else {
                                    Circle().fill(palette.elevated)
                                }
                            }
                            .overlay {
                                Circle().strokeBorder(palette.borderStrong, lineWidth: 1)
                            }
                            .overlay(alignment: .topTrailing) {
                                if jumpState.unreadBelowCount > 0 {
                                    KMentionBadge(count: jumpState.unreadBelowCount)
                                        .accessibilityHidden(true)
                                        .alignmentGuide(.top) { $0.height / 2 }
                                        .alignmentGuide(.trailing) { $0.width - KoderaTokens.Space.s1 }
                                }
                            }
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(Text("conversation.jump_to_bottom"))
                    .accessibilityValue(Text(verbatim: jumpState.unreadBelowCount > 0 ? "\(jumpState.unreadBelowCount)" : ""))
                    .padding(KoderaTokens.Space.s4)
                }
            }
            .overlay(alignment: .top) {
                if let copyToastID {
                    KToast(message: String(localized: "conversation.message_copied"), tone: .ok)
                        .padding(KoderaTokens.Space.s4)
                        .allowsHitTesting(false)
                        .id(copyToastID)
                        .task(id: copyToastID) {
                            do { try await Task.sleep(for: .seconds(2)) } catch { return }
                            withAnimation(Self.timelineSpring(reduceMotion: reduceMotion)) { self.copyToastID = nil }
                        }
                }
            }
        }
    }

    private static let bottomSentinelID = "timeline-bottom-sentinel"

    private func scrollToBottom(proxy: ScrollViewProxy) {
        let scroll = { proxy.scrollTo(Self.bottomSentinelID, anchor: .bottom) }
        // Retarget an in-flight animation without starting a second completion handler.
        if isProgrammaticBottomScroll {
            scroll()
        } else if reduceMotion {
            scroll()
            jumpState = ConversationJumpState()
        } else if #available(iOS 17, *) {
            isProgrammaticBottomScroll = true
            withAnimation(Self.timelineSpring(reduceMotion: false), completionCriteria: .removed) {
                scroll()
            } completion: {
                isProgrammaticBottomScroll = false
                bottomVisibilityChanged(isBottomSentinelVisible)
            }
        } else if jumpState.isAtBottom {
            // iOS 16 has no animation completion to reconcile a transient sentinel disappearance.
            scroll()
        } else {
            withAnimation(Self.timelineSpring(reduceMotion: false)) { scroll() }
        }
    }

    private func bottomVisibilityChanged(_ visible: Bool) {
        isBottomSentinelVisible = visible
        guard visible || !isProgrammaticBottomScroll else { return }
        jumpState = .reduce(current: jumpState, isNowAtBottom: visible, newAppendedCount: 0, isOwnMessage: false)
    }

    private func toggleReaction(_ emoji: String, on message: MatrixTimelineMessage) {
        triggerHapticImpact()
        model.launchFencedTask { await model.toggleReaction(on: message, emojiKey: emoji) }
    }

    private func dateSeparator(_ bucket: ConversationDayBucket, now: Date, calendar: Calendar) -> some View {
        let label = ConversationTimelineGrouping.formatDateHeader(
            bucket, locale: locale, timeZone: timeZone, now: now, calendar: calendar,
            todayLabel: String(localized: "conversation.date_today", locale: locale),
            yesterdayLabel: String(localized: "conversation.date_yesterday", locale: locale)
        )
        let hairline = kodera.metrics.hairline(displayScale: displayScale)
        return HStack(spacing: KoderaTokens.Space.s2) {
            palette.borderSoft.frame(height: hairline).accessibilityHidden(true)
            Text(verbatim: label)
                .koderaTextStyle(.caption)
                .foregroundStyle(palette.ink3)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, KoderaTokens.Space.s3)
                .padding(.vertical, KoderaTokens.Space.s1)
                .background(palette.muted, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.full))
                .layoutPriority(1)
                .accessibilityAddTraits(.isHeader)
            palette.borderSoft.frame(height: hairline).accessibilityHidden(true)
        }
    }

    /// Never "no messages" before the channel has loaded: loading says so, and a failed load offers to try again.
    @ViewBuilder
    private func timelinePlaceholder(_ placeholder: ChannelConversationModel.TimelinePlaceholder) -> some View {
        switch placeholder {
        case .loading:
            VStack(spacing: KoderaTokens.Space.s3) {
                ForEach([KoderaTokens.Space.s8, KoderaTokens.Space.s2, KoderaTokens.Space.s12], id: \.self) { inset in
                    HStack(alignment: .top, spacing: KoderaTokens.Space.s2) {
                        KSkeleton(width: KoderaTokens.Mobile.Avatar.sm, height: KoderaTokens.Mobile.Avatar.sm,
                                  cornerRadius: KoderaTokens.Radius.full)
                        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                            KSkeleton(width: KoderaTokens.Space.s12 + inset, height: KoderaTokens.Space.s2)
                            KSkeleton(height: KoderaTokens.Space.s3)
                        }
                    }
                    .padding(.trailing, inset)
                    .accessibilityHidden(true)
                }
                Text("conversation.status_connecting")
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(palette.ink2)
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityFocused($focusedTimelineState, equals: .loading)
            }
        case .failed:
            let notice = model.loadNotice
            if let textKey = notice.textKey {
                let actionLabel: Text? = notice.actionKey.map { Text(LocalizedStringKey($0)) }
                let retryAction: (() -> Void)? = notice.actionKey == nil ? nil : { reloadTimeline() }
                KEmptyState(icon: .warning,
                            title: Text(LocalizedStringKey(textKey))
                                .accessibilityFocused($focusedTimelineState, equals: .failed),
                            actionLabel: actionLabel,
                            isActionEnabled: !model.isSyncing,
                            onAction: retryAction)
            } else if let actionKey = notice.actionKey {
                VStack(spacing: KoderaTokens.Space.s4) {
                    ZStack {
                        Circle()
                            .fill(palette.muted)
                            .frame(width: KoderaTokens.Mobile.Avatar.xl + KoderaTokens.Space.s2,
                                   height: KoderaTokens.Mobile.Avatar.xl + KoderaTokens.Space.s2)
                        KIcon(.warning, size: .xl)
                            .foregroundStyle(palette.ink3)
                    }
                    KButton(Text(LocalizedStringKey(actionKey)), variant: .primary, size: .lg,
                            isEnabled: !model.isSyncing, action: reloadTimeline)
                        .accessibilityFocused($focusedTimelineState, equals: .failed)
                }
                .padding(KoderaTokens.Space.s6)
                .frame(maxWidth: .infinity)
            }
        case .empty:
            KEmptyState(icon: .chat, title: Text("conversation.empty_timeline")
                .accessibilityFocused($focusedTimelineState, equals: .empty))
        }
    }

    private func reloadTimeline() {
        if model.timelinePlaceholder == .failed { retryRequested = true }
        model.reload()
    }

    private func announceTimelineState(_ placeholder: ChannelConversationModel.TimelinePlaceholder?) {
        let update = Self.timelineAccessibilityUpdate(for: placeholder, afterRetry: retryRequested)
        retryRequested = update.retryStillPending
        if let focus = update.focus { focusedTimelineState = focus }
        if update.announcesFailure {
            let notice = model.loadNotice
            if let key = notice.textKey ?? notice.actionKey {
                UIAccessibility.post(notification: .announcement, argument: NSLocalizedString(key, comment: ""))
            }
        }
    }

    struct TimelineAccessibilityUpdate: Equatable {
        /// The timeline state VoiceOver focus moves to. Each state is its own focus target, so a spinner that
        /// turns into a failure (or an empty channel) is a real focus move, never a silent no-op.
        var focus: ChannelConversationModel.TimelinePlaceholder?
        var announcesFailure: Bool
        var retryStillPending: Bool
    }

    /// A failed first load is announced once. After "Try again", VoiceOver focus follows the state that
    /// replaces the button (the spinner, then the failure or the empty channel) instead of falling back to the
    /// top of the screen; the focused element reads itself, so nothing is announced on top of it.
    static func timelineAccessibilityUpdate(
        for placeholder: ChannelConversationModel.TimelinePlaceholder?,
        afterRetry: Bool
    ) -> TimelineAccessibilityUpdate {
        switch placeholder {
        case .loading:
            return TimelineAccessibilityUpdate(focus: afterRetry ? .loading : nil, announcesFailure: false,
                                               retryStillPending: afterRetry)
        case .failed:
            return TimelineAccessibilityUpdate(focus: afterRetry ? .failed : nil, announcesFailure: !afterRetry,
                                               retryStillPending: false)
        case .empty:
            return TimelineAccessibilityUpdate(focus: afterRetry ? .empty : nil, announcesFailure: false,
                                               retryStillPending: false)
        case nil:
            return TimelineAccessibilityUpdate(focus: nil, announcesFailure: false, retryStillPending: false)
        }
    }

    private var composerSection: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            if let replyTarget = model.activeReplyTarget {
                HStack(spacing: KoderaTokens.Space.s2) {
                    VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                        Text("conversation.replying_to")
                            .foregroundStyle(palette.accentInk)
                        Text(verbatim: "\(replyTarget.senderDisplayName): \(replyTarget.body)")
                            .foregroundStyle(palette.ink2)
                            .lineLimit(dynamicTypeSize.isAccessibilitySize ? 3 : 1)
                    }
                    .koderaTextStyle(.caption)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    KIconButton(.close, accessibilityLabel: Text("conversation.cancel_reply"),
                                action: model.clearReplyTarget)
                }
                .padding(.horizontal, KoderaTokens.Space.s3)
                .padding(.vertical, KoderaTokens.Space.s1)
                .background(palette.accentSoft)
                .overlay(alignment: .leading) { palette.action.frame(width: KoderaTokens.Space.s1) }
                .clipShape(RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
            }

            if model.canCancelInFlightUpload {
                HStack(spacing: KoderaTokens.Space.s2) {
                    ProgressView()
                        .tint(palette.action)
                    Text("attachment.uploading_status")
                        .koderaTextStyle(.caption)
                        .foregroundStyle(palette.ink2)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    KButton(Text("attachment.cancel_upload_action"), variant: .secondary, size: .sm) {
                        model.cancelInFlightUpload()
                    }
                }
                .padding(.horizontal, KoderaTokens.Space.s3)
                .padding(.vertical, KoderaTokens.Space.s1)
                .background(palette.muted, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
            }

            if !model.stagedAttachments.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: KoderaTokens.Space.s2) {
                        ForEach(Array(model.stagedAttachments.enumerated()), id: \.offset) { index, item in
                            HStack(spacing: KoderaTokens.Space.s1) {
                                Text(verbatim: item.filename)
                                    .koderaTextStyle(.monoCaption)
                                    .foregroundStyle(palette.ink)
                                KIconButton(.close, accessibilityLabel: Text("conversation.remove_attachment")) {
                                    model.removeStagedAttachment(at: index)
                                }
                            }
                            .padding(.leading, KoderaTokens.Space.s3)
                            .background(palette.muted, in: Capsule())
                        }
                    }
                }
            }

            HStack(alignment: .bottom, spacing: KoderaTokens.Space.s2) {
                let attachForeground = model.canCompose ? palette.ink2 : palette.onDisabled
                let attachBackground = model.canCompose ? palette.muted : palette.disabled
                let attachIcon = KIcon(.add)
                PhotosPicker(selection: $selectedPhotos, maxSelectionCount: 5, matching: .any(of: [.images])) {
                    attachIcon
                        .foregroundStyle(attachForeground)
                        .frame(width: KoderaTokens.Mobile.Composer.attachSize, height: KoderaTokens.Mobile.Composer.attachSize)
                        .background(attachBackground, in: Circle())
                        .frame(minWidth: KoderaTokens.Mobile.HitTarget.minimum, minHeight: KoderaTokens.Mobile.HitTarget.minimum)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .disabled(!model.canCompose)
                .accessibilityLabel(Text("conversation.attach_action"))

                let fieldShape = RoundedRectangle(cornerRadius: KoderaTokens.Radius.xl)
                let fieldInteractive = model.canCompose
                TextField(text: $model.composerText,
                          prompt: Text("conversation.composer_placeholder")
                            .foregroundColor(fieldInteractive ? palette.placeholder : palette.onDisabled),
                          axis: .vertical) { EmptyView() }
                    .focused($composerFocused)
                    .foregroundStyle(fieldInteractive ? palette.ink : palette.onDisabled)
                    .koderaTextStyle(.body)
                    .lineLimit(1...KoderaTokens.Mobile.Composer.maxLines)
                    .padding(.horizontal, KoderaTokens.Space.s3)
                    .padding(.vertical, KoderaTokens.Space.s2)
                    .frame(minHeight: KoderaTokens.Mobile.Composer.minHeight)
                    .background(fieldInteractive ? palette.sunken : palette.disabled, in: fieldShape)
                    .overlay {
                        fieldShape.strokeBorder(fieldInteractive ? palette.borderInput : palette.borderSoft,
                                                lineWidth: kodera.metrics.hairline(displayScale: displayScale))
                    }
                    .frame(minHeight: KoderaTokens.Mobile.HitTarget.minimum)
                    .contentShape(Rectangle())
                    .simultaneousGesture(TapGesture().onEnded { if fieldInteractive { composerFocused = true } })
                    .disabled(!fieldInteractive)
                    .accessibilityLabel(Text("conversation.composer_label"))

                Button {
                    triggerHapticImpact()
                    model.launchFencedTask { await model.sendComposerMessage() }
                } label: {
                    KIcon(.send, size: .sm)
                        .foregroundStyle(model.canSend ? palette.onInverse : palette.onDisabled)
                        .frame(width: KoderaTokens.Mobile.Composer.sendSize, height: KoderaTokens.Mobile.Composer.sendSize)
                        .background(model.canSend ? palette.action : palette.disabled, in: Circle())
                        .kHitTarget()
                }
                .buttonStyle(.plain)
                .disabled(!model.canSend)
                .accessibilityLabel(Text("conversation.send_action"))
            }
        }
        .padding(.horizontal, KoderaTokens.Space.s4)
        .padding(.vertical, KoderaTokens.Space.s3)
        .background(palette.surface)
    }

    private func loadSelectedPhotos(_ items: [PhotosPickerItem]) async {
        for (idx, item) in items.enumerated() {
            guard let rawData = try? await item.loadTransferable(type: Data.self),
                  !rawData.isEmpty else {
                continue
            }
            let mime = Self.sniffImageMimeType(rawData)
            let ext: String
            switch mime {
            case .png: ext = "png"
            case .webp: ext = "webp"
            case .gif: ext = "gif"
            default: ext = "jpg"
            }
            if let payload = try? AttachmentUploadPayload(
                filename: "media-\(idx + 1).\(ext)",
                contentType: mime,
                data: rawData
            ) {
                model.stageAttachment(payload)
            }
        }
    }

    private static func sniffImageMimeType(_ data: Data) -> AttachmentMimeType {
        let prefix = Array(data.prefix(12))
        if prefix.starts(with: [0x89, 0x50, 0x4E, 0x47]) { return .png }
        if prefix.starts(with: [0xFF, 0xD8, 0xFF]) { return .jpeg }
        if prefix.starts(with: [0x47, 0x49, 0x46, 0x38]) { return .gif }
        if prefix.count >= 12,
           prefix[0...3] == [0x52, 0x49, 0x46, 0x46],
           prefix[8...11] == [0x57, 0x45, 0x42, 0x50] {
            return .webp
        }
        return .jpeg
    }

    private func triggerHapticImpact() {
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
    }
}

@MainActor
struct ConversationMessageRow: View {
    let message: MatrixTimelineMessage
    var isGroupedContinuation = false
    var canToggleReactions: Bool = true
    let canRetrySend: Bool
    let failedSendHint: ChannelConversationModel.FailedSendHint?
    let canDeleteFailedSend: Bool
    let palette: KoderaTokens.Palette
    let onReply: () -> Void
    let onOpenActions: () -> Void
    let onSelectEmoji: (String) -> Void
    let onRetrySend: (String) -> Void
    let onDeleteFailedSend: (String) -> Void
    var isHighlighted: Bool = false
    var onOpenAttachment: ((AttachmentMetadataRef) -> Void)? = nil
    var canCancelUpload: Bool = false
    var onCancelUpload: ((String) -> Void)? = nil

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.locale) private var locale
    @Environment(\.timeZone) private var timeZone
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.kodera) private var kodera
    @Environment(\.displayScale) private var displayScale
    @GestureState private var swipeOffset: CGFloat = 0
    @GestureState private var didTriggerSwipeHaptic = false

    private let swipeReplyThreshold: CGFloat = 48.0

    var body: some View {
        if message.deliveryStatus == .failed {
            failedRow
        } else {
            deliveredOrSendingRow
        }
    }

    /// What VoiceOver reads on a failed message and which custom actions it offers, as catalogue keys. The row is
    /// one element: its value says "Not sent" (and the hint, when there is one); Try again is offered only when it
    /// can work, Delete always.
    struct FailedRowAccessibility: Equatable {
        let valueKeys: [String]
        let actionKeys: [String]
    }

    static func failedRowAccessibility(
        canRetry: Bool,
        hint: ChannelConversationModel.FailedSendHint?
    ) -> FailedRowAccessibility {
        FailedRowAccessibility(
            valueKeys: ["conversation.failed.status"] + (hint.map { [$0.key] } ?? []),
            actionKeys: (canRetry ? ["conversation.failed.retry"] : []) + ["conversation.failed.delete"]
        )
    }

    private var canRetryThisMessage: Bool { message.transactionId != nil && canRetrySend }
    private var canDeleteThisMessage: Bool { message.transactionId != nil && canDeleteFailedSend }

    /// A message whose send failed: "Not sent", Try again and Delete on its own row. No reply, reaction or share:
    /// it does not exist for anybody else.
    private var failedRow: some View {
        let accessibility = Self.failedRowAccessibility(canRetry: canRetryThisMessage, hint: failedSendHint)
        return VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            replyPreviewView

            HStack(alignment: .firstTextBaseline, spacing: KoderaTokens.Space.s2) {
                Text(verbatim: message.senderDisplayName)
                    .font(NativeTypography.emphasis)
                    .foregroundStyle(palette.ink)
                Spacer(minLength: KoderaTokens.Space.s2)
                Label("conversation.failed.status", systemImage: "exclamationmark.circle")
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.badInk)
            }

            messageContent

            if let hint = failedSendHint {
                Text(LocalizedStringKey(hint.key))
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.ink2)
                    .fixedSize(horizontal: false, vertical: true)
            }

            // Side by side when they fit, stacked at large text sizes.
            ViewThatFits(in: .horizontal) {
                HStack(spacing: KoderaTokens.Space.s2) { failedActionButtons }
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) { failedActionButtons }
            }
        }
        .padding(KoderaTokens.Space.s4)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg))
        .overlay(
            RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg)
                .stroke(palette.borderSoft, lineWidth: 1)
        )
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: Self.failedRowLabel(for: message)))
        .accessibilityValue(Self.joinedText(accessibility.valueKeys))
        .accessibilityHint(Text("conversation.failed.actions"))
        .accessibilityActions {
            ForEach(accessibility.actionKeys, id: \.self) { key in
                Button(LocalizedStringKey(key)) { performFailedAction(key) }
            }
        }
    }

    @ViewBuilder
    private var failedActionButtons: some View {
        Button {
            performFailedAction("conversation.failed.retry")
        } label: {
            Label("conversation.failed.retry", systemImage: "arrow.clockwise")
                .font(NativeTypography.caption)
                .foregroundStyle(canRetryThisMessage ? palette.accentInk : palette.ink3)
                .frame(minWidth: KoderaTokens.Space.s12, minHeight: KoderaTokens.Space.s12)
                .padding(.horizontal, KoderaTokens.Space.s2)
                .contentShape(Rectangle())
        }
        .buttonStyle(.bordered)
        .disabled(!canRetryThisMessage)

        Button {
            performFailedAction("conversation.failed.delete")
        } label: {
            Label("conversation.failed.delete", systemImage: "trash")
                .font(NativeTypography.caption)
                .foregroundStyle(palette.badInk)
                .frame(minWidth: KoderaTokens.Space.s12, minHeight: KoderaTokens.Space.s12)
                .padding(.horizontal, KoderaTokens.Space.s2)
                .contentShape(Rectangle())
        }
        .buttonStyle(.bordered)
        .disabled(!canDeleteThisMessage)
    }

    private func performFailedAction(_ key: String) {
        guard let transactionId = message.transactionId else { return }
        switch key {
        case "conversation.failed.retry":
            if canRetryThisMessage { onRetrySend(transactionId) }
        case "conversation.failed.delete":
            if canDeleteThisMessage { onDeleteFailedSend(transactionId) }
        default:
            break
        }
    }

    /// What VoiceOver reads for a failed message: everything the row shows. The quoted message it replies to is read
    /// as the row draws it (`replyPreviewView`), after the author.
    static func failedRowLabel(for message: MatrixTimelineMessage) -> String {
        var parts = [message.senderDisplayName]
        if let preview = message.replyPreview { parts.append("\(preview.sender): \(preview.bodyExcerpt)") }
        if !message.body.isEmpty { parts.append(message.body) }
        parts.append(contentsOf: message.attachments.map(\.filename))
        return parts.joined(separator: ", ")
    }

    private static func joinedText(_ keys: [String]) -> Text {
        keys.enumerated().reduce(Text(verbatim: "")) { text, item in
            let part = Text(LocalizedStringKey(item.element))
            return item.offset == 0 ? part : text + Text(verbatim: ". ") + part
        }
    }

    @ViewBuilder
    private var replyPreviewView: some View {
        if let preview = message.replyPreview {
            HStack(spacing: KoderaTokens.Space.s2) {
                Rectangle()
                    .fill(palette.action)
                    .frame(width: KoderaTokens.Space.s1)
                Text(verbatim: "\(preview.sender): \(preview.bodyExcerpt)")
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.ink2)
                    .lineLimit(1)
            }
            .padding(.vertical, KoderaTokens.Space.s1)
        }
    }

    @ViewBuilder
    private var messageContent: some View {
        if !message.body.isEmpty {
            Text(verbatim: message.body)
                .font(NativeTypography.body)
                .foregroundStyle(palette.ink)
                .fixedSize(horizontal: false, vertical: true)
        }
        if !message.attachments.isEmpty {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                ForEach(message.attachments, id: \.id) { ref in
                    if let onOpenAttachment {
                        Button {
                            onOpenAttachment(ref)
                        } label: {
                            HStack(spacing: KoderaTokens.Space.s2) {
                                Text(verbatim: "\(ref.contentType.isAudio ? "🎤" : "📎") \(ref.filename)")
                                    .font(NativeTypography.monoCaption)
                                    .foregroundStyle(palette.accentInk)
                                    .lineLimit(1)
                                Text(verbatim: AttachmentPreviewSheet.formattedSize(ref.sizeBytes))
                                    .koderaTextStyle(.caption)
                                    .foregroundStyle(palette.ink3)
                            }
                            .padding(.horizontal, KoderaTokens.Space.s3)
                            .padding(.vertical, KoderaTokens.Space.s2)
                            .kHitTarget()
                            .background(palette.muted, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.sm))
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel(Text(verbatim: "\(ref.filename), \(AttachmentPreviewSheet.formattedSize(ref.sizeBytes))"))
                    } else {
                        Text(verbatim: "\(ref.contentType.isAudio ? "🎤" : "📎") \(ref.filename)")
                            .font(NativeTypography.monoCaption)
                            .foregroundStyle(palette.accentInk)
                            .padding(.horizontal, KoderaTokens.Space.s3)
                            .padding(.vertical, KoderaTokens.Space.s2)
                            .background(palette.muted, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.sm))
                    }
                }
                if canCancelUpload, let txnId = message.transactionId, let onCancelUpload {
                    HStack(spacing: KoderaTokens.Space.s2) {
                        ProgressView()
                            .tint(palette.action)
                        Text("attachment.uploading_status")
                            .koderaTextStyle(.caption)
                            .foregroundStyle(palette.ink2)
                        Spacer(minLength: 0)
                        KButton(Text("attachment.cancel_upload_action"), variant: .secondary, size: .sm) {
                            onCancelUpload(txnId)
                        }
                    }
                    .padding(.top, KoderaTokens.Space.s1)
                }
            }
        }
    }

    private var deliveredOrSendingRow: some View {
        let canReply = ChannelConversationModel.canReply(to: message)
        return HStack(alignment: .top, spacing: KoderaTokens.Space.s2) {
            if isGroupedContinuation {
                Color.clear
                    .frame(width: KoderaTokens.Mobile.Avatar.sm, height: KoderaTokens.Mobile.Avatar.sm)
                    .accessibilityHidden(true)
            } else {
                KAvatar(name: message.senderDisplayName, identity: message.sender, size: .sm, isDecorative: true)
            }
            messageColumn
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
                .simultaneousGesture(LongPressGesture().onEnded { _ in
                    guard !message.isRedacted && message.deliveryStatus != .failed && swipeOffset == 0 else { return }
                    onOpenActions()
                })
            if !message.isRedacted && message.deliveryStatus != .failed {
                let actions = String(localized: "conversation.message_actions")
                KIconButton(.more, accessibilityLabel: Text(verbatim: "\(message.senderDisplayName), \(actions)"),
                            action: onOpenActions)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(isHighlighted ? KoderaTokens.Space.s2 : 0)
        .background(
            isHighlighted ? palette.accentSoft : Color.clear,
            in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md)
        )
        .contentShape(Rectangle())
        .offset(x: canReply ? swipeOffset : 0)
        .animation(swipeOffset == 0 ? ChannelConversationView.timelineSpring(reduceMotion: reduceMotion) : nil,
                   value: swipeOffset == 0)
        .simultaneousGesture(swipeToReply(enabled: canReply), including: canReply ? .all : .subviews)
        .onChange(of: didTriggerSwipeHaptic) { triggered in
            if triggered, canReply { onReply() }
        }
    }

    private func swipeToReply(enabled: Bool) -> some Gesture {
        DragGesture(minimumDistance: 20)
            .updating($swipeOffset) { value, offset, _ in
                guard enabled, value.translation.width > abs(value.translation.height) else { return }
                offset = min(value.translation.width, KoderaTokens.Space.s12)
            }
            .updating($didTriggerSwipeHaptic) { value, triggered, _ in
                guard enabled, !triggered, value.translation.width >= swipeReplyThreshold,
                      value.translation.width > abs(value.translation.height) else { return }
                triggered = true
            }
    }

    private var messageColumn: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            if !isGroupedContinuation {
                let layout = dynamicTypeSize.isAccessibilitySize
                    ? AnyLayout(VStackLayout(alignment: .leading, spacing: KoderaTokens.Space.s1))
                    : AnyLayout(HStackLayout(alignment: .firstTextBaseline, spacing: KoderaTokens.Space.s2))
                layout {
                    Text(verbatim: message.senderDisplayName)
                        .koderaTextStyle(.author)
                        .foregroundStyle(palette.ink)
                    if let time = ConversationTimelineGrouping.formatMessageTime(
                        originServerTs: message.originServerTs, locale: locale, timeZone: timeZone
                    ) {
                        Text(verbatim: time)
                            .koderaTextStyle(.caption)
                            .foregroundStyle(palette.ink3)
                    }
                    messageBadges
                }
            } else {
                messageBadges
            }
            replyPreviewView

            if message.isRedacted {
                Text("conversation.redacted_placeholder")
                    .font(NativeTypography.body)
                    .foregroundStyle(palette.ink3)
            } else if isGroupedContinuation {
                let time = ConversationTimelineGrouping.formatMessageTime(
                    originServerTs: message.originServerTs, locale: locale, timeZone: timeZone
                )
                let parts = [message.senderDisplayName, time, message.body] + message.attachments.map(\.filename)
                let label = parts.compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: ", ")
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) { messageContent }
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(Text(verbatim: label))
            } else {
                messageContent
            }

            if !message.reactions.isEmpty && !message.isRedacted {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: KoderaTokens.Space.s2) {
                        ForEach(message.reactions, id: \.key) { reaction in
                            Button {
                                onSelectEmoji(reaction.key)
                            } label: {
                                HStack(spacing: KoderaTokens.Space.s1) {
                                    Text(verbatim: reaction.key)
                                        .font(NativeTypography.body)
                                    Text(verbatim: "\(reaction.count)")
                                        .font(NativeTypography.monoCaption)
                                        .foregroundStyle(reaction.isSelectedByMe ? palette.accentInk : palette.ink2)
                                }
                                .padding(.horizontal, KoderaTokens.Space.s3)
                                .frame(minWidth: KoderaTokens.Space.s12, minHeight: KoderaTokens.Space.s12)
                                .background(
                                    reaction.isSelectedByMe ? palette.accentSoft : palette.muted,
                                    in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.full)
                                )
                                .overlay(
                                    RoundedRectangle(cornerRadius: KoderaTokens.Radius.full)
                                        .stroke(reaction.isSelectedByMe ? palette.action : palette.borderSoft,
                                                lineWidth: kodera.metrics.hairline(displayScale: displayScale))
                                )
                            }
                            .buttonStyle(.plain)
                            .disabled(!(ChannelConversationModel.canReact(to: message) && canToggleReactions))
                            .accessibilityLabel(Text(verbatim: "\(reaction.key) \(reaction.count)"))
                            .accessibilityValue(
                                Text(LocalizedStringKey(
                                    reaction.isSelectedByMe
                                        ? "conversation.reaction_selected"
                                        : "conversation.reaction_not_selected"
                                ))
                            )
                            .accessibilityAddTraits(reaction.isSelectedByMe ? [.isSelected] : [])
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private var messageBadges: some View {
        if message.isEdited && !message.isRedacted {
            Text("conversation.edited_badge")
                .koderaTextStyle(.caption)
                .foregroundStyle(palette.ink3)
        }
        deliveryStatusView
    }

    @ViewBuilder
    private var deliveryStatusView: some View {
        switch message.deliveryStatus {
        case .sending:
            Text("conversation.delivery_sending")
                .koderaTextStyle(.caption)
                .foregroundStyle(palette.ink3)
        case .failed, .sent:
            // A failed message has its own row (`failedRow`).
            EmptyView()
        }
    }
}
