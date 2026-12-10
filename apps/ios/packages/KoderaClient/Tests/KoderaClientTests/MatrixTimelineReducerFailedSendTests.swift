import XCTest
import KoderaDomain
@testable import KoderaClient

/// Failed optimistic messages: removing one on Delete, and showing stored ones again when a channel is reopened
/// (through `enqueueOptimisticSend` then `markOptimisticFailed`), with their order, reply target and attachments.
final class MatrixTimelineReducerFailedSendTests: XCTestCase {
    private let me = "@member:community.kodera.test"

    private func welcome(_ id: String = "$welcome", body: String = "Bienvenue", ts: Int64 = 1_000) -> MatrixRawTimelineEvent {
        MatrixRawTimelineEvent(type: "m.room.message", eventId: id, sender: "@guide:community.kodera.test",
                               originServerTs: ts, msgtype: "m.text", body: body)
    }

    private func attachment(_ name: String) throws -> AttachmentMetadataRef {
        try AttachmentMetadataRef(id: "0192f3a4-5b6c-7d8e-9f01-23456789ab01", filename: name,
                                  contentType: .png, sizeBytes: 12)
    }

    func testRemovesOnlyTheFailedMessageItIsGiven() {
        var reducer = MatrixTimelineReducer(ownUserId: me)
        reducer.applyEvents([welcome()])
        reducer.enqueueOptimisticSend(transactionId: "t1", body: "First", nowMs: 2_000)
        reducer.enqueueOptimisticSend(transactionId: "t2", body: "Second", nowMs: 3_000)
        reducer.markOptimisticFailed(transactionId: "t1")
        reducer.markOptimisticFailed(transactionId: "t2")

        XCTAssertTrue(reducer.removeFailedOptimistic(transactionId: "t1"))
        XCTAssertEqual(reducer.messages.map(\.body), ["Bienvenue", "Second"])
        XCTAssertEqual(reducer.messages.last?.deliveryStatus, .failed)
        // Removing it twice, or an unknown one, changes nothing.
        XCTAssertFalse(reducer.removeFailedOptimistic(transactionId: "t1"))
        XCTAssertFalse(reducer.removeFailedOptimistic(transactionId: "unknown"))
        XCTAssertEqual(reducer.messages.count, 2)
    }

    func testNeverRemovesASendingOrSentMessage() {
        var reducer = MatrixTimelineReducer(ownUserId: me)
        reducer.enqueueOptimisticSend(transactionId: "sending", body: "On its way", nowMs: 1_000)
        reducer.enqueueOptimisticSend(transactionId: "sent", body: "Delivered", nowMs: 2_000)
        reducer.acknowledgeOptimisticSend(transactionId: "sent", eventId: "$sent")
        reducer.enqueueOptimisticSend(transactionId: "retrying", body: "Again", nowMs: 3_000)
        reducer.markOptimisticFailed(transactionId: "retrying")
        reducer.markOptimisticRetrying(transactionId: "retrying")

        XCTAssertFalse(reducer.removeFailedOptimistic(transactionId: "sending"))
        XCTAssertFalse(reducer.removeFailedOptimistic(transactionId: "sent"))
        XCTAssertFalse(reducer.removeFailedOptimistic(transactionId: "retrying"))
        XCTAssertEqual(reducer.messages.map(\.body), ["On its way", "Delivered", "Again"])
    }

    func testARemovedTransactionCanBeShownAgainWithTheSameKey() {
        var reducer = MatrixTimelineReducer(ownUserId: me)
        reducer.enqueueOptimisticSend(transactionId: "t1", body: "Hello", nowMs: 1_000)
        reducer.markOptimisticFailed(transactionId: "t1")
        let key = reducer.messages[0].key
        XCTAssertTrue(reducer.removeFailedOptimistic(transactionId: "t1"))
        XCTAssertTrue(reducer.messages.isEmpty)

        reducer.enqueueOptimisticSend(transactionId: "t1", body: "Hello", nowMs: 1_000)
        reducer.markOptimisticFailed(transactionId: "t1")
        XCTAssertEqual(reducer.messages.map(\.key), [key])
        XCTAssertEqual(reducer.messages[0].deliveryStatus, .failed)
        // Try again then works on it as on any failed send.
        reducer.markOptimisticRetrying(transactionId: "t1")
        reducer.acknowledgeOptimisticSend(transactionId: "t1", eventId: "$t1")
        XCTAssertEqual(reducer.messages[0].deliveryStatus, .sent)
    }

    func testReinjectedFailedMessagesKeepOrderReplyTargetAndAttachments() throws {
        // A reopened channel: its loaded messages first, then the stored failed messages, in the order written.
        var reducer = MatrixTimelineReducer(ownUserId: me)
        reducer.applyEvents([welcome(), welcome("$later", body: "Plus tard", ts: 5_000)])
        let photo = try attachment("photo.png")
        let stored: [(txn: String, body: String, reply: String?, attachments: [AttachmentMetadataRef], ms: Int64)] = [
            ("t1", "Réponse", "$welcome", [], 2_000),
            ("t2", "", nil, [photo], 3_000),
            ("t3", "Troisième", nil, [], 4_000),
        ]
        for send in stored {
            reducer.enqueueOptimisticSend(transactionId: send.txn, body: send.body, replyToEventId: send.reply,
                                          attachments: send.attachments, nowMs: send.ms)
            reducer.markOptimisticFailed(transactionId: send.txn)
        }

        let messages = reducer.messages
        XCTAssertEqual(messages.map(\.transactionId), [nil, nil, "t1", "t2", "t3"])
        XCTAssertEqual(messages.suffix(3).map(\.deliveryStatus), [.failed, .failed, .failed])
        XCTAssertEqual(messages[2].replyToEventId, "$welcome")
        XCTAssertEqual(messages[2].replyPreview?.bodyExcerpt, "Bienvenue")
        XCTAssertEqual(messages[3].attachments, [photo])
        XCTAssertEqual(messages[3].body, "")
        XCTAssertEqual(messages[4].body, "Troisième")
        XCTAssertTrue(messages.suffix(3).allSatisfy { $0.sender == me && $0.eventId == nil })

        // Removing the middle one leaves the others in place.
        XCTAssertTrue(reducer.removeFailedOptimistic(transactionId: "t2"))
        XCTAssertEqual(reducer.messages.compactMap(\.transactionId), ["t1", "t3"])
    }

    func testMovingAFailedMessageAfterLoadedMessagesPutsItLast() {
        // A failed message shown before the channel loads, then moved after the loaded messages.
        var reducer = MatrixTimelineReducer(ownUserId: me)
        reducer.enqueueOptimisticSend(transactionId: "t1", body: "Pas envoyé", nowMs: 1_000)
        reducer.markOptimisticFailed(transactionId: "t1")
        reducer.applyEvents([welcome()])
        XCTAssertEqual(reducer.messages.map(\.body), ["Pas envoyé", "Bienvenue"])

        XCTAssertTrue(reducer.removeFailedOptimistic(transactionId: "t1"))
        reducer.enqueueOptimisticSend(transactionId: "t1", body: "Pas envoyé", nowMs: 1_000)
        reducer.markOptimisticFailed(transactionId: "t1")
        XCTAssertEqual(reducer.messages.map(\.body), ["Bienvenue", "Pas envoyé"])
        XCTAssertEqual(reducer.messages.last?.deliveryStatus, .failed)
    }

    func testAFailedMessageTheServerHoldsBecomesSentInsteadOfBeingRemoved() {
        var reducer = MatrixTimelineReducer(ownUserId: me)
        reducer.enqueueOptimisticSend(transactionId: "t1", body: "Hello", nowMs: 1_000)
        reducer.markOptimisticFailed(transactionId: "t1")
        reducer.applyEvents([MatrixRawTimelineEvent(type: "m.room.message", eventId: "$t1", sender: me,
                                                    originServerTs: 1_001, msgtype: "m.text", body: "Hello",
                                                    transactionId: "t1")])
        XCTAssertEqual(reducer.messages.map(\.deliveryStatus), [.sent])
        XCTAssertFalse(reducer.removeFailedOptimistic(transactionId: "t1"))
        XCTAssertEqual(reducer.messages.count, 1)
    }
}
