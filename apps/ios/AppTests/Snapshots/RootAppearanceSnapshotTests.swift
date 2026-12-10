import KoderaAuth
import KoderaClient
import SwiftUI
import UIKit
import XCTest
@testable import Kodera

/// Exercise the real root preference under system traits, rather than forcing
/// a dark environment in the test. No account, persisted session or network is used.
@MainActor
final class RootAppearanceSnapshotTests: XCTestCase {
    func testEntry() async throws {
        let variants: [(name: String, style: UIUserInterfaceStyle, size: UIContentSizeCategory)] = [
            ("dark", .dark, .large),
            ("light", .light, .large),
            ("large", .light, .accessibilityExtraLarge),
        ]
        for variant in variants {
            let suite = "io.kodera.root-appearance.tests." + UUID().uuidString
            let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
            defer { defaults.removePersistentDomain(forName: suite) }
            let session = AppSessionModel(
                configuration: .unconfigured,
                service: nil,
                store: InMemoryTokenStore(),
                defaults: defaults,
                channels: OrganisationChannelsLoader(),
                requesterFactory: { _, _, _ in
                    XCTFail("The signed-out appearance fixture must not create a requester")
                    throw FixtureFailure.unexpectedRequest
                }
            )
            await session.start()
            XCTAssertEqual(session.phase, .signedOut)
            defer { session.setForeground(false) }

            KoderaSnapshot.assert(
                RootView(session: session)
                    .environment(\.accessibilityReduceMotion, true)
                    .environment(\.locale, Locale(identifier: "en")),
                canvas: CGSize(width: 402, height: 874),
                style: variant.style,
                contentSize: variant.size,
                named: variant.name
            )
        }
    }

    private enum FixtureFailure: Error {
        case unexpectedRequest
    }
}
