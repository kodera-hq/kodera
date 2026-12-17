import XCTest
import KoderaClient
import LiveKit
@testable import KoderaMedia

final class KoderaMediaTests: XCTestCase {
    func testSdkVersionPinMatchesTrackDF2() {
        XCTAssertEqual(KoderaMediaModule.sdkVersion, "2.21.0")
    }

    @MainActor
    func testParticipantIdAndDisplayNameMapping() {
        XCTAssertEqual(
            LiveKitMediaEngine.participantId(from: "@lea:community.kodera.example|DEVICE99"),
            "@lea:community.kodera.example"
        )
        XCTAssertEqual(
            LiveKitMediaEngine.displayName(for: "@lea:community.kodera.example|DEVICE99", liveKitName: nil),
            "lea"
        )
        XCTAssertEqual(
            LiveKitMediaEngine.displayName(for: "@lea:community.kodera.example|DEVICE99", liveKitName: "Léa Rousseau"),
            "Léa Rousseau"
        )
    }

    @MainActor
    func testDisconnectReasonMapping() {
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(nil), .clientInitiated)
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(.cancelled), .clientInitiated)
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(.participantRemoved), .removed)
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(.roomDeleted), .roomClosed)
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(.duplicateIdentity), .elsewhere)
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(.insufficientPermissions), .insufficientPermissions)
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(.network), .connectionLost)
    }

    @MainActor
    func testDisconnectWhenIdleIsSafeAndIdempotent() async {
        let engine = LiveKitMediaEngine()
        await engine.disconnect()
        await engine.disconnect()
    }
}
