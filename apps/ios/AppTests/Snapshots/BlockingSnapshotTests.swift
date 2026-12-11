import SwiftUI
import UIKit
import XCTest
import KoderaClient
import KoderaDomain
@testable import Kodera

@MainActor
final class BlockingSnapshotTests: XCTestCase {
    private let variants: [(String, UIUserInterfaceStyle, UIContentSizeCategory)] = [
        ("dark", .dark, .large), ("light", .light, .large), ("large", .dark, .accessibilityExtraLarge),
    ]

    func testBlockingStates() {
        for state in BlockingViewState.allCases where state != .ready {
            for (name, style, size) in variants {
                captureIfRequested(BlockingStateView(state: state, onRetry: {}, onSignOut: {}),
                    name: "p0-blocking-ios-\(state.rawValue)-\(name)", style: style, size: size)
                var footerFrame: CGRect?
                KoderaSnapshot.assert(BlockingStateView(state: state, onRetry: {}, onSignOut: {},
                    onSignOutLayout: { footerFrame = $0 }),
                    canvas: CGSize(width: 393, height: 852), style: style, contentSize: size,
                    named: "p0-blocking-ios-\(state.rawValue)-\(name)")
                // The focused companion prevents the full-page background diluting one-point footer drift.
                KoderaSnapshot.assert(BlockingStateView(state: state, onRetry: {}, onSignOut: {})
                    .frame(width: 393, height: 852)
                    .frame(width: 393, height: 100, alignment: .bottom).clipped(),
                    canvas: CGSize(width: 393, height: 100), style: style, contentSize: size,
                    named: "p0-blocking-ios-\(state.rawValue)-\(name)-footer")
                if let footerFrame {
                    XCTAssertTrue(CGRect(x: 0, y: 0, width: 393, height: 852).contains(footerFrame),
                                  "Sign out outside viewport: \(state) \(name) \(footerFrame)")
                    XCTAssertGreaterThanOrEqual(footerFrame.height, KoderaTokens.Space.s12)
                } else { XCTFail("Sign out footer was not rendered: \(state) \(name)") }
            }
        }
    }

    func testAroundMeWithTwoPeople() throws {
        let session = try nearbySession()
        for (name, style, size) in variants {
            captureIfRequested(ScrollViewReader { proxy in
                ScrollView {
                    self.aroundMe(session)
                    Color.clear.frame(height: 1).id("bottom")
                }
                .task { proxy.scrollTo("bottom", anchor: .bottom) }
            }, name: "p0-blocking-ios-around-me-\(name)", style: style, size: size)
            // A document canvas includes both people and the single shared action, including at AX3.
            KoderaSnapshot.assert(aroundMe(session), canvas: CGSize(width: 393, height: name == "large" ? 2600 : 1600),
                                  style: style, contentSize: size, named: "p0-blocking-ios-around-me-\(name)")
        }
        session.clearProvisioning()
    }

    /// Optional local evidence handshake: the host shows fake state and the lane runner captures it.
    /// No credentials or deployment configuration are used, and CI never enables this path.
    private func captureIfRequested<V: View>(_ view: V, name: String, style: UIUserInterfaceStyle,
                                            size: UIContentSizeCategory) {
        guard ProcessInfo.processInfo.environment["BLOCKING_CAPTURE"] == "1" else { return }
        guard let scene = UIApplication.shared.connectedScenes.first as? UIWindowScene else {
            XCTFail("No simulator scene for capture"); return
        }
        let window = UIWindow(windowScene: scene)
        window.windowLevel = .alert + 1
        window.overrideUserInterfaceStyle = style
        let content = view.environment(\.colorScheme, style == .light ? .light : .dark)
            .environment(\.dynamicTypeSize, size == .accessibilityExtraLarge ? .accessibility3 : .large)
            .frame(width: 393, height: 852)
        window.rootViewController = UIHostingController(rootView: content)
        window.makeKeyAndVisible()
        RunLoop.main.run(until: Date().addingTimeInterval(0.5))
        let marker = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("blocking-capture-ready")
        do {
            try name.write(to: marker, atomically: true, encoding: .utf8)
            let deadline = Date().addingTimeInterval(20)
            while FileManager.default.fileExists(atPath: marker.path), Date() < deadline {
                RunLoop.main.run(until: Date().addingTimeInterval(0.05))
            }
            XCTAssertFalse(FileManager.default.fileExists(atPath: marker.path), "Capture was not acknowledged: \(name)")
        } catch { XCTFail("Capture handshake failed: \(error)") }
        window.isHidden = true
    }

    private func aroundMe(_ session: VoluntaryProximityRadioSession) -> some View {
        AroundMeSnapshotPage(session: session)
    }

    private func nearbySession() throws -> VoluntaryProximityRadioSession {
        let session = VoluntaryProximityRadioSession(gattDriver: SnapshotGatt(), bonjourDriver: SnapshotBonjour())
        let now = ProximityBounds.currentUnixSeconds()
        try session.provision(organisationId: "11111111-1111-4111-8111-111111111111", scopeTag: "example",
            workspaceMasterKey: Data(repeating: 1, count: 32), deviceSeed: Data(repeating: 2, count: 32))
        session.handleSceneForegroundChange(isActive: true)
        try session.grantForegroundConsent()
        try session.startVoluntarySession(nowUnixSeconds: now)
        session.mergeBrokerPeers([
            ProximityBrokerPeer(handle: "Camille", statusNote: "Here", rollingPseudonym: "1111111111111111",
                transport: "broker", distanceBand: "near", expiresInSeconds: 1800, expiresAt: now + 1800),
            ProximityBrokerPeer(handle: "Alex", statusNote: "Nearby", rollingPseudonym: "2222222222222222",
                transport: "broker", distanceBand: "near", expiresInSeconds: 1800, expiresAt: now + 1800),
        ])
        return session
    }
}

@MainActor
private final class SnapshotGatt: ProximityGattRadioDriver {
    var onPeerTokenObserved: (@MainActor (Data, Int) -> Void)?
    func startAdvertisingAndScanning(ephemeralToken: Data) throws {}
    func stopAll() {}
}
@MainActor
private final class SnapshotBonjour: ProximityBonjourLanDriver {
    var onPeerTxtObserved: (@MainActor ([String: String]) -> Void)?
    func startAdvertisingAndBrowsing(txtRecord: [String: String], quicPort: UInt16) throws {}
    func stopAll() {}
}

@MainActor
private struct AroundMeSnapshotPage: View {
    let session: VoluntaryProximityRadioSession
    @Environment(\.colorScheme) private var colorScheme
    var body: some View {
        ProximityVoluntaryCheckInView(session: session, onOpenProximity: {},
            clearsProvisioningOnDisappear: false, reduceMotionOverride: true)
            .padding(KoderaTokens.Space.s5)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            .background(KoderaTokens.activePalette(for: colorScheme).page)
            .environment(\.scenePhase, .active)
    }
}
