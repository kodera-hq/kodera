import XCTest
@testable import KoderaDomain

final class MessageSearchMatcherTests: XCTestCase {
    func testFoldForSearchStripsDiacriticsLowercasesAndCollapsesUnicodeSpaces() {
        XCTAssertEqual(
            MessageSearchMatcher.foldForSearch("  Élève\u{00A0}\tÀ\nL'ÉCOLE  "),
            " eleve a l'ecole "
        )
        XCTAssertEqual(MessageSearchMatcher.queryTerms("e"), [])
        XCTAssertEqual(MessageSearchMatcher.queryTerms("  a  "), [])
        XCTAssertEqual(MessageSearchMatcher.queryTerms("Élève   école"), ["eleve", "ecole"])
    }

    func testSearchMessagesMatchesMultiTermAndAuthorNewestFirstExcludingRedacted() {
        let timeline = [
            SearchableMessage(id: "1", eventId: "$1", body: "Bonjour élève", senderDisplayName: "Alice", originServerTs: 100),
            SearchableMessage(id: "2", eventId: "$2", body: "Rendez-vous demain", senderDisplayName: "Élodie", originServerTs: 200),
            SearchableMessage(id: "3", eventId: "$3", body: "Élève supprimé", senderDisplayName: "Alice", originServerTs: 300, isRedacted: true),
            SearchableMessage(id: "4", eventId: "$4", body: "Rapport prêt", senderDisplayName: "Alice", attachmentFilenames: ["eleve-notes.pdf"], originServerTs: 400),
        ]

        let result = MessageSearchMatcher.searchMessages(timeline, query: "alice eleve")
        XCTAssertFalse(result.hasMore)
        XCTAssertEqual(result.matches.map(\.id), ["4", "1"])

        let authorMatch = MessageSearchMatcher.searchMessages(timeline, query: "elodie rendez")
        XCTAssertEqual(authorMatch.matches.map(\.id), ["2"])
    }

    func testSearchMessagesRespectsLimitAndHasMore() {
        let timeline = (1...55).map { idx in
            SearchableMessage(id: "\(idx)", eventId: "$\(idx)", body: "Project update \(idx)", senderDisplayName: "Bob", originServerTs: Int64(idx))
        }
        let result = MessageSearchMatcher.searchMessages(timeline, query: "project")
        XCTAssertEqual(result.matches.count, MessageSearchMatcher.maxResults)
        XCTAssertTrue(result.hasMore)
        XCTAssertEqual(result.matches.first?.id, "55")
        XCTAssertEqual(result.matches.last?.id, "6")
    }

    func testExcerptOfCutsOnWordBoundaryAndCollapsesWhitespace() {
        XCTAssertEqual(MessageSearchMatcher.excerptOf("Hello\n\tworld  !"), "Hello world !")
        let sentence = "One two three four five six seven eight nine ten eleven twelve"
        let cut = MessageSearchMatcher.excerptOf(sentence, maxLength: 30)
        XCTAssertTrue(cut.hasSuffix("…"))
        XCTAssertEqual(cut, "One two three four five six…")

        let longWord = String(repeating: "x", count: 50)
        let hardCut = MessageSearchMatcher.excerptOf(longWord, maxLength: 20)
        XCTAssertEqual(hardCut, String(repeating: "x", count: 20) + "…")
    }
}
