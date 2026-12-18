import XCTest
@testable import KoderaDomain

final class DirectConversationsTests: XCTestCase {
    func testRoomIdValidationAcceptsClassicAndMSC4291AndRejectsUnsafe() {
        XCTAssertTrue(DirectConversations.isMatrixRoomId("!abc123:example.org"))
        XCTAssertTrue(DirectConversations.isMatrixRoomId("!abc123:example.org:8448"))
        XCTAssertTrue(DirectConversations.isMatrixRoomId("!aB0._=-"))
        XCTAssertFalse(DirectConversations.isMatrixRoomId(""))
        XCTAssertFalse(DirectConversations.isMatrixRoomId("abc123:example.org"))
        XCTAssertFalse(DirectConversations.isMatrixRoomId("!bad..id:example.org"))
        XCTAssertFalse(DirectConversations.isMatrixRoomId("!bad/path:example.org"))
        XCTAssertFalse(DirectConversations.isMatrixRoomId("!bad?q=1:example.org"))
        XCTAssertFalse(DirectConversations.isMatrixRoomId("!" + String(repeating: "a", count: 255)))
    }

    func testServiceUserIdDetection() {
        XCTAssertTrue(DirectConversations.isServiceUserId("@kodera-agent:team.kodera.test"))
        XCTAssertTrue(DirectConversations.isServiceUserId("@room-access:team.kodera.test"))
        XCTAssertFalse(DirectConversations.isServiceUserId("@alice:team.kodera.test"))
        XCTAssertFalse(DirectConversations.isServiceUserId("not-a-user"))
    }

    func testSanitizeDirectMapAndDirectRooms() {
        let raw: [String: [String]] = [
            "@alice:example.org": ["!r1:example.org", "!r1:example.org", "bad", "!r2"],
            "@bob:example.org": ["!r2"],
            "not-a-user": ["!r3:example.org"],
            "@empty:example.org": ["not-a-room"],
        ]
        let sanitized = DirectConversations.sanitizeDirectMap(raw)
        XCTAssertEqual(sanitized, [
            "@alice:example.org": ["!r1:example.org", "!r2"],
            "@bob:example.org": ["!r2"],
        ])
        let rooms = DirectConversations.directRooms(from: sanitized)
        XCTAssertEqual(rooms, [
            "!r1:example.org": ["@alice:example.org"],
            "!r2": ["@alice:example.org", "@bob:example.org"],
        ])
    }

    func testDirectPeopleEnforcesBoundsDeduplicatesExcludesSelfAndSorts() throws {
        let me = "@me:example.org"
        let people = try DirectConversations.directPeople(
            [" @bob:example.org ", me, "@alice:example.org", "@bob:example.org"],
            ownUserId: me
        )
        XCTAssertEqual(people, ["@alice:example.org", "@bob:example.org"])

        XCTAssertThrowsError(try DirectConversations.directPeople([me], ownUserId: me)) { error in
            XCTAssertEqual(error as? DirectConversationError, .emptyOrTooManyPeople)
        }
        let nine = (1...9).map { "@u\($0):example.org" }
        XCTAssertThrowsError(try DirectConversations.directPeople(nine, ownUserId: me)) { error in
            XCTAssertEqual(error as? DirectConversationError, .emptyOrTooManyPeople)
        }
        let eight = (1...8).map { "@u\($0):example.org" }
        XCTAssertEqual(try DirectConversations.directPeople(eight, ownUserId: me).count, 8)

        XCTAssertThrowsError(try DirectConversations.directPeople(["invalid"], ownUserId: me)) { error in
            XCTAssertEqual(error as? DirectConversationError, .invalidUserId)
        }
    }

    func testExistingDirectWithDirectAndWithoutDirect() {
        let initial: [String: [String]] = [
            "@alice:example.org": ["!dm1:example.org"],
        ]
        let added = DirectConversations.withDirect(
            initial,
            roomId: "!group1",
            people: ["@alice:example.org", "@bob:example.org"]
        )
        XCTAssertEqual(added["@alice:example.org"], ["!dm1:example.org", "!group1"])
        XCTAssertEqual(added["@bob:example.org"], ["!group1"])

        let rooms = DirectConversations.directRooms(from: added)
        XCTAssertEqual(
            DirectConversations.existingDirect(
                rooms: rooms,
                people: ["@bob:example.org", "@alice:example.org"],
                isJoined: { $0 == "!group1" }
            ),
            "!group1"
        )
        XCTAssertNil(
            DirectConversations.existingDirect(
                rooms: rooms,
                people: ["@alice:example.org", "@bob:example.org"],
                isJoined: { _ in false }
            )
        )

        let removed = DirectConversations.withoutDirect(added, roomId: "!group1")
        XCTAssertEqual(removed, ["@alice:example.org": ["!dm1:example.org"]])
        XCTAssertNil(removed["@bob:example.org"])
    }

    func testDirectSummaryDropsExcerptWhenConfidential() {
        let confidential = DirectSummary(
            roomId: "!sec:example.org",
            userIds: ["@alice:example.org"],
            name: "Alice",
            unread: 2,
            lastMessageExcerpt: "secret",
            isConfidential: true
        )
        XCTAssertNil(confidential.lastMessageExcerpt)
    }
}
