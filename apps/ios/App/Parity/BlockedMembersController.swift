import Foundation
import KoderaClient
import KoderaDomain

/// The members the signed-in member blocked in the loaded organisation, in memory only.
///
/// The server owns the list: a member is added or removed here only once the server confirmed it. Everything is
/// bound to one organisation and one generation, and `reset()` retires both, so a late answer for another account
/// or organisation changes nothing.
@MainActor
final class BlockedMembersController: ObservableObject {
    typealias PageReader = @Sendable (CoreRequester, UUID, String?) async -> Result<BlockedMembersPage, CoreSafetyError>

    enum LoadState: Equatable {
        case idle, loading, loaded
        case failed(CoreSafetyError)
    }

    /// Below the server's maximum, so a page of the longest possible user IDs still fits the reply size limit.
    nonisolated static let pageSize = 100
    static let maxPages = 50
    /// A list read while a block or unblock was confirmed is out of date and is read again, up to this many times.
    static let maxReads = 3

    nonisolated static let readFromCore: PageReader = { requester, organisationId, cursor in
        await CoreSafetyClient(requester: requester)
            .listBlockedMembers(organisationId: organisationId, cursor: cursor, limit: pageSize)
    }

    @Published private(set) var members: [BlockedMemberRecord] = []
    @Published private(set) var loadState: LoadState = .idle
    private(set) var organisationId: UUID?
    /// Every sender whose messages are hidden: the user IDs the server gave, plus the senders already resolved to a
    /// blocked membership, for blocks the server returned without a user ID.
    private(set) var blockedSenders: Set<String> = []
    /// Called when `blockedSenders` changed, except by `reset()`.
    var onBlockedSendersChanged: (() -> Void)?

    private var membershipBySender: [String: UUID] = [:]
    private var pendingMemberships: Set<UUID> = []
    private var generation: UInt64 = 0
    private var confirmedChanges: UInt64 = 0
    /// Whether the server of this organisation has shown that it offers blocking.
    private var serverConfirmedSupport = false
    private(set) var loadTask: Task<Void, Never>?

    func reset() {
        generation &+= 1
        loadTask?.cancel()
        loadTask = nil
        organisationId = nil
        members = []
        blockedSenders = []
        membershipBySender = [:]
        pendingMemberships = []
        serverConfirmedSupport = false
        loadState = .idle
    }

    /// Keeps hiding what is hidden, but has the list read again with the next workspace load.
    func expire() {
        if loadState == .loaded { loadState = .idle }
    }

    private func activate(_ organisationId: UUID) {
        guard self.organisationId != organisationId else { return }
        reset()
        self.organisationId = organisationId
    }

    func isBlocked(membershipId: UUID) -> Bool { members.contains { $0.membershipId == membershipId } }

    /// The sender a blocked member writes as, when it is known.
    func sender(for record: BlockedMemberRecord) -> String? {
        record.matrixUserId
            ?? membershipBySender.filter { $0.value == record.membershipId }.map(\.key).min()
    }

    /// Senders the server resolved to a membership. They outlive the conversation they were resolved in, so a block
    /// without a user ID keeps hiding its messages in every conversation opened later.
    func recordResolvedSenders(_ resolved: [String: UUID], organisationId: UUID) {
        guard !resolved.isEmpty else { return }
        if self.organisationId == nil { activate(organisationId) }
        guard self.organisationId == organisationId else { return }
        membershipBySender.merge(resolved) { _, new in new }
        publishBlockedSenders()
    }

    /// A block or unblock whose answer was lost may have been accepted: a read already running may predate it and has
    /// to start over.
    func noteAmbiguousMutation() { confirmedChanges &+= 1 }

    /// Reads the whole list. A read already running for this organisation is joined, not repeated.
    @discardableResult
    func refresh(organisationId: UUID, requester: CoreRequester, reader: @escaping PageReader,
                 onSessionEnded: @escaping @MainActor (CoreSafetyError) -> Void) -> Task<Void, Never> {
        activate(organisationId)
        if let loadTask { return loadTask }
        let generation = generation
        loadState = .loading
        let task = Task { @MainActor [weak self] in
            guard let self, self.generation == generation else { return }
            await self.load(organisationId: organisationId, generation: generation, requester: requester,
                            reader: reader, onSessionEnded: onSessionEnded)
        }
        loadTask = task
        return task
    }

    private func load(organisationId: UUID, generation: UInt64, requester: CoreRequester, reader: PageReader,
                      onSessionEnded: @MainActor (CoreSafetyError) -> Void) async {
        // However this ends, cancelled included, a later refresh must not join a read that is over.
        var outcome = LoadState.failed(.unavailable)
        defer { if self.generation == generation { finishLoad(outcome) } }
        for _ in 0..<Self.maxReads {
            let changesBefore = confirmedChanges
            let (read, failure, answered) = await Self.readAll(organisationId: organisationId, requester: requester,
                                                               reader: reader)
            // Ending the session can retire this generation first; the caller still has to hear of it.
            if let failure, failure == .signedOut || failure == .signedOutNotWiped { onSessionEnded(failure) }
            guard self.generation == generation, !Task.isCancelled else { return }
            if answered { serverConfirmedSupport = true }
            guard confirmedChanges == changesBefore else { continue }
            // A server that does not offer blocking yet has no list: nobody is blocked there. Once it has shown that
            // it does, or somebody is blocked, the same answer is a failure and everybody hidden stays hidden.
            if failure == .notFound, !serverConfirmedSupport, members.isEmpty {
                outcome = .loaded
                return
            }
            remember(read)
            members = failure == nil ? read : merging(read)
            outcome = failure.map(LoadState.failed) ?? .loaded
            return
        }
    }

    /// An incomplete read never unhides anybody: it only adds the members it did return, and a user ID it leaves out
    /// does not erase a known one.
    private func merging(_ read: [BlockedMemberRecord]) -> [BlockedMemberRecord] {
        let returned = Set(read.map(\.membershipId))
        let completed = read.map { record in
            guard record.matrixUserId == nil,
                  let known = members.first(where: { $0.membershipId == record.membershipId })?.matrixUserId else {
                return record
            }
            return BlockedMemberRecord(id: record.id, membershipId: record.membershipId, matrixUserId: known,
                                       createdAt: record.createdAt)
        }
        return completed + members.filter { !returned.contains($0.membershipId) }
    }

    /// Keeps the user IDs the server gave, for a later answer that leaves them out.
    private func remember(_ records: [BlockedMemberRecord]) {
        for record in records {
            if let sender = record.matrixUserId { membershipBySender[sender] = record.membershipId }
        }
    }

    private func finishLoad(_ state: LoadState) {
        loadTask = nil
        loadState = state
        publishBlockedSenders()
    }

    /// `answered` says whether the server returned at least one page.
    private static func readAll(organisationId: UUID, requester: CoreRequester, reader: PageReader) async
        -> (members: [BlockedMemberRecord], failure: CoreSafetyError?, answered: Bool) {
        var members: [BlockedMemberRecord] = []
        var seen: Set<UUID> = []
        var cursors: Set<String> = []
        var cursor: String?
        for _ in 0..<maxPages {
            switch await reader(requester, organisationId, cursor) {
            case let .success(page):
                members += page.items.filter { seen.insert($0.membershipId).inserted }
                guard page.hasMore else { return (members, nil, true) }
                guard let next = page.nextCursor, cursors.insert(next).inserted else {
                    return (members, .protocolViolation, true)
                }
                cursor = next
            case let .failure(error): return (members, error, cursor != nil)
            }
            if Task.isCancelled { return (members, .unavailable, true) }
        }
        return (members, .protocolViolation, true)
    }

    /// `sender` is the verified sender the member was blocked from, kept in case the server returns no user ID.
    func block(membershipId: UUID, sender: String?, organisationId: UUID, idempotencyKey: UUID,
               requester: CoreRequester) async -> Result<BlockedMemberRecord, CoreSafetyError> {
        activate(organisationId)
        guard pendingMemberships.insert(membershipId).inserted else { return .failure(.conflict) }
        let generation = generation
        defer { if self.generation == generation { pendingMemberships.remove(membershipId) } }
        // Closing the sheet cancels its task, not a request the server may already have accepted.
        let result = await Task {
            await CoreSafetyClient(requester: requester).blockMember(
                organisationId: organisationId, membershipId: membershipId, idempotencyKey: idempotencyKey)
        }.value
        guard self.generation == generation else { return result.flatMap { _ in .failure(.unavailable) } }
        if case let .success(record) = result {
            confirmedChanges &+= 1
            serverConfirmedSupport = true
            remember([record])
            if let sender { membershipBySender[sender] = membershipId }
            members = [record] + members.filter { $0.membershipId != membershipId }
            publishBlockedSenders()
        }
        return result
    }

    func unblock(membershipId: UUID, organisationId: UUID, requester: CoreRequester) async
        -> Result<Void, CoreSafetyError> {
        guard self.organisationId == organisationId, isBlocked(membershipId: membershipId) else {
            return .failure(.notFound)
        }
        guard pendingMemberships.insert(membershipId).inserted else { return .failure(.conflict) }
        let generation = generation
        defer { if self.generation == generation { pendingMemberships.remove(membershipId) } }
        var result = await Task {
            await CoreSafetyClient(requester: requester).unblockMember(
                organisationId: organisationId, membershipId: membershipId)
        }.value
        guard self.generation == generation else { return result.flatMap { _ in .failure(.unavailable) } }
        // Not blocked any more, from another device for instance: that is what was asked for.
        if case .failure(.notFound) = result { result = .success(()) }
        if case .success = result {
            confirmedChanges &+= 1
            serverConfirmedSupport = true
            members.removeAll { $0.membershipId == membershipId }
            publishBlockedSenders()
        }
        return result
    }

    private func publishBlockedSenders() {
        let blocked = Set(members.map(\.membershipId))
        var senders = Set(members.compactMap(\.matrixUserId))
        for (sender, membershipId) in membershipBySender where blocked.contains(membershipId) {
            senders.insert(sender)
        }
        guard senders != blockedSenders else { return }
        blockedSenders = senders
        onBlockedSendersChanged?()
    }
}
