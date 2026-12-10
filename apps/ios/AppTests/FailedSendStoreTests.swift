import Foundation
import XCTest
import KoderaDomain
@testable import Kodera
@testable import KoderaClient

/// The session's failed sends: kept per organisation and channel, in the order written, released with the
/// session, and held in memory only.
@MainActor
final class FailedSendStoreTests: XCTestCase {
    private let orgA = "11111111-1111-4111-8111-111111111111"
    private let orgB = "44444444-4444-4444-8444-444444444444"
    private let general = "22222222-2222-4222-8222-222222222222"
    private let random = "33333333-3333-4333-8333-333333333333"

    private func send(_ txn: String, _ body: String = "Unsent body", writtenAt: Int64 = 1_000) throws -> FailedSend {
        FailedSend(
            transactionId: txn,
            senderUserId: "@member:community.kodera.test",
            roomId: "!general:community.kodera.test",
            body: body,
            replyToEventId: nil,
            shownAttachments: [],
            stagedPayloads: [try AttachmentUploadPayload(filename: "photo.png", contentType: .png, data: Data([7, 7, 7]))],
            uploadedRefs: [],
            writtenAtMs: writtenAt
        )
    }

    func testKeepsSendsPerOrganisationAndChannelInTheOrderWritten() throws {
        let store = FailedSendStore()
        store.record(try send("late", writtenAt: 3_000), organisationId: orgA, channelId: general)
        store.record(try send("early", writtenAt: 1_000), organisationId: orgA, channelId: general)
        store.record(try send("same-ms-first", writtenAt: 2_000), organisationId: orgA, channelId: general)
        store.record(try send("same-ms-second", writtenAt: 2_000), organisationId: orgA, channelId: general)
        store.record(try send("other-channel"), organisationId: orgA, channelId: random)
        store.record(try send("other-org"), organisationId: orgB, channelId: general)

        XCTAssertEqual(store.sends(organisationId: orgA, channelId: general).map(\.transactionId),
                       ["early", "same-ms-first", "same-ms-second", "late"])
        XCTAssertEqual(store.sends(organisationId: orgA, channelId: random).map(\.transactionId), ["other-channel"])
        // The same channel id in another organisation is another channel.
        XCTAssertEqual(store.sends(organisationId: orgB, channelId: general).map(\.transactionId), ["other-org"])
        XCTAssertTrue(store.sends(organisationId: orgB, channelId: random).isEmpty)
        XCTAssertEqual(store.count, 6)
    }

    func testFailingAgainUpdatesInPlaceAndSuccessOrDeleteForgets() throws {
        let store = FailedSendStore()
        store.record(try send("a", "First", writtenAt: 1_000), organisationId: orgA, channelId: general)
        store.record(try send("b", "Second", writtenAt: 2_000), organisationId: orgA, channelId: general)
        // Failed again after the photo was uploaded: only what remains to upload is kept.
        let ref = try AttachmentMetadataRef(id: "0192f3a4-5b6c-7d8e-9f01-23456789ab01", filename: "photo.png",
                                            contentType: .png, sizeBytes: 3)
        let again = FailedSend(transactionId: "a", senderUserId: "@member:community.kodera.test",
                               roomId: "!general:community.kodera.test", body: "First",
                               replyToEventId: nil, shownAttachments: [ref], stagedPayloads: [], uploadedRefs: [ref],
                               writtenAtMs: 1_000)
        store.record(again, organisationId: orgA, channelId: general)
        let kept = store.sends(organisationId: orgA, channelId: general)
        XCTAssertEqual(kept.map(\.transactionId), ["a", "b"])
        XCTAssertEqual(kept[0].uploadedRefs, [ref])
        XCTAssertTrue(kept[0].stagedPayloads.isEmpty)

        // Try again succeeded for one, the member deleted the other.
        store.remove(transactionId: "a", organisationId: orgA, channelId: general)
        XCTAssertEqual(store.sends(organisationId: orgA, channelId: general).map(\.transactionId), ["b"])
        store.remove(transactionId: "b", organisationId: orgB, channelId: general)
        XCTAssertEqual(store.count, 1, "removing in another organisation removes nothing here")
        store.remove(transactionId: "b", organisationId: orgA, channelId: general)
        XCTAssertEqual(store.count, 0)
        XCTAssertTrue(store.sends(organisationId: orgA, channelId: general).isEmpty)
    }

    /// Releasing is terminal, whatever the fence: a store its session let go of refuses every write and every
    /// observer, so a conversation that still holds it can keep nothing in it.
    func testReleasingIsTerminalEvenWhileItsFenceIsValid() throws {
        let fence = SessionFence()
        let store = FailedSendStore(fence: fence)
        store.record(try send("a"), organisationId: orgA, channelId: general)
        store.releaseAll()
        XCTAssertFalse(fence.isInvalidated)
        XCTAssertTrue(store.isReleased)
        XCTAssertEqual(store.count, 0)
        store.record(try send("late"), organisationId: orgA, channelId: general)
        XCTAssertEqual(store.count, 0)
        XCTAssertTrue(store.sends(organisationId: orgA, channelId: general).isEmpty)
        XCTAssertNil(store.observeAccepted(organisationId: orgA, channelId: general) { _, _ in
            XCTFail("a released store tells nobody anything")
        })
    }

    /// The server accepted a send: the store forgets it and tells the conversations open on that channel (and only
    /// that channel), until they stop listening or the store is released.
    func testAnAcceptedSendIsForgottenAndTheChannelIsTold() throws {
        let store = FailedSendStore()
        store.record(try send("a"), organisationId: orgA, channelId: general)
        store.record(try send("b"), organisationId: orgA, channelId: general)
        var told: [String] = []
        let generalToken = store.observeAccepted(organisationId: orgA, channelId: general) { txn, eventId in
            told.append("\(txn) \(eventId)")
        }
        let otherToken = store.observeAccepted(organisationId: orgB, channelId: general) { txn, _ in
            told.append("other organisation \(txn)")
        }
        XCTAssertNotNil(generalToken)
        XCTAssertNotNil(otherToken)

        store.accepted(transactionId: "a", eventId: "$a", organisationId: orgA, channelId: general)
        XCTAssertEqual(told, ["a $a"])
        XCTAssertEqual(store.sends(organisationId: orgA, channelId: general).map(\.transactionId), ["b"])

        store.stopObserving(generalToken)
        store.accepted(transactionId: "b", eventId: "$b", organisationId: orgA, channelId: general)
        XCTAssertEqual(told, ["a $a"], "a conversation that stopped listening is not told")
        XCTAssertEqual(store.count, 0)

        store.releaseAll()
        store.accepted(transactionId: "c", eventId: "$c", organisationId: orgB, channelId: general)
        XCTAssertEqual(told, ["a $a"], "a released store tells nobody anything")
    }

    func testTheStoreOfAnEndedSessionIsEmptyAndRefusesWrites() async throws {
        let fence = SessionFence()
        let store = FailedSendStore(fence: fence)
        store.record(try send("a"), organisationId: orgA, channelId: general)
        XCTAssertFalse(store.isReleased)

        fence.invalidate()
        // Even before the owner releases it, nothing of the ended session can be read.
        XCTAssertTrue(store.isReleased)
        XCTAssertEqual(store.count, 0)
        XCTAssertTrue(store.sends(organisationId: orgA, channelId: general).isEmpty)
        store.record(try send("late"), organisationId: orgA, channelId: general)
        store.releaseAll()
        XCTAssertEqual(store.count, 0)
        XCTAssertTrue(store.sends(organisationId: orgA, channelId: general).isEmpty)

        // A conversation still holding it after the session ended writes nothing into it, neither when a send
        // fails nor when it closes with a send on its way.
        let transport = GatedConversationTransport()
        await transport.stopHolding()
        let channel = WorkspaceChannel(id: general, kind: .text, name: "general", templateKey: nil, topic: "",
                                       lifecycle: .active, roomState: .ready, isConfidential: false)
        let model = ChannelConversationModel(scope: try XCTUnwrap(ChannelConversationScope(organisationId: orgA, channel: channel)),
                                             transport: transport, failedSends: store)
        XCTAssertTrue(model.messages.isEmpty)
        await model.bootstrap()
        await transport.failSends(true)
        model.composerText = "After the session"
        await model.sendComposerMessage()
        XCTAssertEqual(model.messages.last?.deliveryStatus, .failed, "the row still says so while it is on screen")
        XCTAssertEqual(store.count, 0)
        model.clear()
        XCTAssertEqual(store.count, 0)
        XCTAssertTrue(store.sends(organisationId: orgA, channelId: general).isEmpty)
    }

    /// Criterion 7 and R9: the store holds plain values in memory, nothing that encodes or persists them, and the
    /// body never reaches a description, so it cannot be logged or written by accident.
    func testHoldsNothingThatCanBePersistedOrPrinted() throws {
        let secret = "Body that must never leave memory"
        let failed = try send("a", secret)
        XCTAssertFalse((failed as Any) is any Encodable, "a failed send must not be encodable")
        XCTAssertFalse((failed as Any) is any Decodable)
        var dumped = ""
        dump(failed, to: &dumped)
        var dumpedList = ""
        dump([failed], to: &dumpedList)
        for printed in [String(describing: failed), String(reflecting: failed), "\(failed)", "\([failed])",
                        dumped, dumpedList] {
            XCTAssertFalse(printed.contains(secret), printed)
            XCTAssertFalse(printed.contains("photo.png"), printed)
        }
        // Reflection shows nothing of it either.
        XCTAssertTrue(Mirror(reflecting: failed).children.isEmpty)

        let store = FailedSendStore()
        store.record(failed, organisationId: orgA, channelId: general)
        XCTAssertFalse((store as Any) is any Encodable)
        // Its only state: the session fence, an in-memory dictionary, whether it was released, and the in-memory
        // observers of open conversations.
        let children = Mirror(reflecting: store).children.map { ($0.label ?? "", String(describing: type(of: $0.value))) }
        XCTAssertEqual(children.map(\.0), ["fence", "sends", "released", "acceptedObservers"])
        XCTAssertEqual(children[0].1, "SessionFence")
        XCTAssertTrue(children[1].1.hasPrefix("Dictionary<"), children[1].1)
        XCTAssertTrue(children[1].1.hasSuffix("Array<FailedSend>>"), children[1].1)
        XCTAssertEqual(children[2].1, "Bool")
        XCTAssertTrue(children[3].1.hasPrefix("Dictionary<"), children[3].1)

        // No persistence, logging or network API in the code that holds unsent bodies (comments aside): the store,
        // and the conversation, which keeps them while they are sent.
        let sources = [("App/FailedSendStore.swift", "final class FailedSendStore"),
                       ("App/ChannelConversationView.swift", "final class ChannelConversationModel")]
        for (file, marker) in sources {
            let path = ConversationSceneLifecycleTests.sourcePath(file)
            let code = try String(contentsOfFile: path, encoding: .utf8)
                .split(separator: "\n", omittingEmptySubsequences: false)
                .map { line in line.range(of: "//").map { String(line[..<$0.lowerBound]) } ?? String(line) }
                .joined(separator: "\n")
            XCTAssertTrue(code.contains(marker), "the scan must read the real source of \(file)")
            for forbidden in ["UserDefaults", "FileManager", "Keychain", "SecItem", "NSKeyedArchiver", "Codable",
                              "Encodable", "Decodable", "JSONEncoder", "PropertyListEncoder", "write(to", "AppStorage",
                              "SceneStorage", "NSUbiquitous", "NSUserActivity", "UIPasteboard", "os_log", "Logger",
                              "print(", "NSLog", "dump(", "URLSession", "CoreData", "SwiftData", "sqlite"] {
                XCTAssertFalse(code.contains(forbidden), "\(file) uses \(forbidden)")
            }
        }
    }
}
