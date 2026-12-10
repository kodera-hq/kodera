import SwiftUI
import UIKit
import XCTest
@testable import Kodera

/// Exercise the real root preference under system traits, rather than forcing
/// a dark environment in the test. No account, persisted session or network is used.
@MainActor
final class RootAppearanceSnapshotTests: XCTestCase {
    func testChannels() async throws {
        let fixture = try RootAppearanceFixture(signedIn: true)
        defer { fixture.cleanUp() }
        await fixture.start()
        try await assertVariants(fixture)
    }

    func testConversation() async throws {
        let fixture = try RootAppearanceFixture(signedIn: true)
        defer { fixture.cleanUp() }
        await fixture.start()
        try await fixture.openConversation()
        try await assertVariants(fixture)
    }

    private func assertVariants(_ fixture: RootAppearanceFixture, testName: String = #function) async throws {
        for variant in [("dark", UIUserInterfaceStyle.dark, UIContentSizeCategory.large),
                        ("light", .light, .large), ("large", .light, .accessibilityExtraLarge)] {
            let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
            let previous = scene.windows.first(where: \.isKeyWindow)
            let window = UIWindow(windowScene: scene)
            window.overrideUserInterfaceStyle = variant.1
            let controller = UIHostingController(rootView: RootView(session: fixture.session)
                .environment(\.locale, Locale(identifier: "en"))
                .environment(\.dynamicTypeSize, variant.2 == .accessibilityExtraLarge ? .accessibility3 : .large))
            window.rootViewController = controller
            window.makeKeyAndVisible()
            defer {
                window.isHidden = true
                window.rootViewController = nil
                previous?.makeKeyAndVisible()
            }
            // A preferred scheme is a presentation preference: it needs a real window and
            // a run-loop turn. The synchronous SwiftUI strategy otherwise snapshots the parent trait.
            try await Task.sleep(for: .milliseconds(700))
            fixture.publishWorkspace()
            try await Task.sleep(for: .milliseconds(200))
            XCTAssertEqual(controller.traitCollection.userInterfaceStyle, .dark)
            let format = UIGraphicsImageRendererFormat()
            format.scale = KoderaSnapshot.displayScale
            let image = UIGraphicsImageRenderer(bounds: controller.view.bounds, format: format).image { _ in
                controller.view.drawHierarchy(in: controller.view.bounds, afterScreenUpdates: true)
            }
            KoderaSnapshot.assert(
                Image(uiImage: image),
                canvas: controller.view.bounds.size, style: variant.1,
                contentSize: variant.2, named: variant.0, testName: testName
            )
        }
    }

    func testEntry() async throws {
        let fixture = try RootAppearanceFixture(signedIn: false)
        defer { fixture.cleanUp() }
        await fixture.start()
        XCTAssertEqual(fixture.session.phase, .signedOut)
        try await assertVariants(fixture)
    }
}
