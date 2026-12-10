import SwiftUI
import XCTest
@testable import Kodera

final class RootAppearanceTests: XCTestCase {
    func testRootColorSchemeIsDark() {
        XCTAssertEqual(RootAppearance.colorScheme, .dark)
    }
}
