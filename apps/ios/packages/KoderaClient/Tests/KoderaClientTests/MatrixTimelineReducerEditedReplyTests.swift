import XCTest
@testable import KoderaClient

/// Edited replies: the quote of the answered message never comes back with the edit, in the timeline or in a preview.
final class MatrixTimelineReducerEditedReplyTests: XCTestCase {
    private let quoted = "@quoted:community.kodera.test"
    private let author = "@author:community.kodera.test"

    private func message(_ id: String, from sender: String, _ body: String, replyTo: String? = nil) -> MatrixRawTimelineEvent {
        MatrixRawTimelineEvent(type: "m.room.message", eventId: id, sender: sender, originServerTs: 1_000,
                               msgtype: "m.text", body: body, replyToEventId: replyTo)
    }

    private func edit(of target: String, body: String, newContent: String?) -> MatrixRawTimelineEvent {
        MatrixRawTimelineEvent(type: "m.room.message", eventId: "$edit", sender: author, originServerTs: 2_000,
                               msgtype: "m.text", body: body, newContentBody: newContent,
                               relationType: "m.replace", relatesToEventId: target)
    }

    func testStripReplyFallbackSeesThroughTheEditPrefix() {
        for (raw, expected) in [
            ("> <\(quoted)> Secret\n> more\n\nAnswer", "Answer"),
            ("* > <\(quoted)> Secret\n> more\n\nAnswer", "Answer"),
            ("* > <\(quoted)> Secret", ""),
            ("* Edited", "* Edited"),
            ("* item\n> quote", "* item\n> quote"),
            ("Plain > text", "Plain > text"),
        ] {
            XCTAssertEqual(MatrixTimelineReducer.stripReplyFallback(raw), expected, raw)
        }
    }

    func testAnEditedReplyShowsOnlyItsOwnText() {
        let quote = "> <\(quoted)> Secret\n> more\n\n"
        for (body, newContent) in [
            ("* \(quote)Edited", nil),
            ("* \(quote)Edited", "\(quote)Edited"),
            ("* \(quote)Edited", "* \(quote)Edited"),
            ("* \(quote)Edited", "Edited"),
        ] as [(String, String?)] {
            var reducer = MatrixTimelineReducer(ownUserId: "@me:community.kodera.test")
            reducer.applyEvents([message("$1", from: quoted, "Secret\nmore"),
                                 message("$2", from: author, quote + "Answer", replyTo: "$1")])
            XCTAssertEqual(reducer.messages.last?.body, "Answer")
            reducer.applyEvents([edit(of: "$2", body: body, newContent: newContent)])
            XCTAssertEqual(reducer.messages.last?.body, "Edited", newContent ?? "no new content")
            XCTAssertEqual(reducer.messages.last?.isEdited, true)
            XCTAssertEqual(reducer.messages.last?.replyToEventId, "$1")
        }
    }

    func testAnEditedMessageThatIsNotAReplyKeepsItsOwnQuote() {
        var reducer = MatrixTimelineReducer(ownUserId: "@me:community.kodera.test")
        reducer.applyEvents([message("$1", from: author, "> A proverb\n\nI agree"),
                             edit(of: "$1", body: "* > A proverb\n\nI disagree", newContent: "> A proverb\n\nI disagree")])
        XCTAssertEqual(reducer.messages.map(\.body), ["> A proverb\n\nI disagree"])
    }
}
