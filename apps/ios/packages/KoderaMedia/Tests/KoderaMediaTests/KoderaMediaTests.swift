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

    func testAdaptiveCaptureProfilePolicy() {
        let lowPower = LiveKitMediaEngine.resolveCaptureProfile(
            isLowPowerMode: true,
            isConstrained: false,
            isExpensive: false
        )
        XCTAssertEqual(lowPower.dimensions, .h360_169)
        XCTAssertEqual(lowPower.fps, 24)

        let cellular = LiveKitMediaEngine.resolveCaptureProfile(
            isLowPowerMode: false,
            isConstrained: false,
            isExpensive: true
        )
        XCTAssertEqual(cellular.dimensions, .h540_169)
        XCTAssertEqual(cellular.fps, 24)

        let constrained = LiveKitMediaEngine.resolveCaptureProfile(
            isLowPowerMode: false,
            isConstrained: true,
            isExpensive: false
        )
        XCTAssertEqual(constrained.dimensions, .h540_169)
        XCTAssertEqual(constrained.fps, 24)

        let wifi = LiveKitMediaEngine.resolveCaptureProfile(
            isLowPowerMode: false,
            isConstrained: false,
            isExpensive: false
        )
        XCTAssertEqual(wifi.dimensions, .h720_169)
        XCTAssertEqual(wifi.fps, 30)
    }

    @MainActor
    func testVideoTrackRegistryFencesByHandleAndMonotonicBindingId() {
        let registry = LiveKitVideoTrackRegistry()
        let handleA = UUID()
        let handleB = UUID()

        XCTAssertEqual(registry.bindingId, 0)
        registry.update(handle: handleA, tracks: [:])
        XCTAssertEqual(registry.bindingId, 1)
        XCTAssertEqual(registry.activeHandle, handleA)
        // Non-nil handle lookup enforces exact match (stale handle returns nil).
        XCTAssertNil(registry.track(forKey: "any", expectedHandle: handleB))

        // Clearing with a stale handle never clobbers the active handle.
        registry.clear(forHandle: handleB)
        XCTAssertEqual(registry.activeHandle, handleA)
        XCTAssertEqual(registry.bindingId, 1)

        registry.clear(forHandle: handleA)
        XCTAssertNil(registry.activeHandle)
        XCTAssertEqual(registry.bindingId, 2)
    }

    func testRoomOptionsDisablesAutomaticBackgroundVideoSuspension() {
        let options = LiveKitMediaEngine.makeRoomOptions(captureOptions: CameraCaptureOptions())
        XCTAssertFalse(options.suspendLocalVideoTracksInBackground, "Kodera must own 100% of camera lifecycle across background/foreground")
        XCTAssertTrue(options.adaptiveStream)
        XCTAssertTrue(options.dynacast)
        XCTAssertTrue(options.stopLocalTrackOnUnpublish)
    }
}
