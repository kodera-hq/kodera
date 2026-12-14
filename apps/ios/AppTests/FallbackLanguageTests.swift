import XCTest

final class FallbackLanguageTests: XCTestCase {
    func testDevelopmentRegionAndFallbackTableAreEnglish() throws {
        XCTAssertEqual(Bundle.main.developmentLocalization, "en")

        let developmentLocalization = try XCTUnwrap(Bundle.main.developmentLocalization)
        let lprojPath = try XCTUnwrap(
            Bundle.main.path(forResource: developmentLocalization, ofType: "lproj"),
            "Expected \(developmentLocalization).lproj in main bundle"
        )
        let fallbackBundle = try XCTUnwrap(Bundle(path: lprojPath))

        XCTAssertEqual(
            fallbackBundle.localizedString(forKey: "session.sign_out", value: nil, table: nil),
            "Sign out"
        )
    }

    func testFrenchLocalizationRemainsIntact() throws {
        let frPath = try XCTUnwrap(
            Bundle.main.path(forResource: "fr", ofType: "lproj"),
            "Expected fr.lproj in main bundle"
        )
        let frenchBundle = try XCTUnwrap(Bundle(path: frPath))

        XCTAssertEqual(
            frenchBundle.localizedString(forKey: "session.sign_out", value: nil, table: nil),
            "Se déconnecter"
        )
    }
}
