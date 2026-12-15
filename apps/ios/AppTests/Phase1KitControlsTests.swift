import SwiftUI
import UIKit
import XCTest
@testable import Kodera

final class Phase1KitControlsTests: XCTestCase {
    func testKButtonColorsFollowMonochromePrimaryAndSemanticVariantsAcrossThemes() {
        for theme in [KoderaTokens.Theme.dark, .black, .light] {
            let palette = theme.palette

            // Decision D2: primary CTA is monochrome ink/page.
            let primary = KButtonColors.resolve(variant: .primary, isEnabled: true, palette: palette)
            XCTAssertEqual(primary.background, palette.ink)
            XCTAssertEqual(primary.foreground, palette.page)
            XCTAssertNil(primary.border)

            let secondary = KButtonColors.resolve(variant: .secondary, isEnabled: true, palette: palette)
            XCTAssertEqual(secondary.background, palette.muted)
            XCTAssertEqual(secondary.foreground, palette.ink)
            XCTAssertEqual(secondary.border, palette.border)

            let tertiary = KButtonColors.resolve(variant: .tertiary, isEnabled: true, palette: palette)
            XCTAssertEqual(tertiary.background, .clear)
            XCTAssertEqual(tertiary.foreground, palette.ink)
            XCTAssertNil(tertiary.border)

            let destructive = KButtonColors.resolve(variant: .destructive, isEnabled: true, palette: palette)
            XCTAssertEqual(destructive.background, palette.badSoft)
            XCTAssertEqual(destructive.foreground, palette.badInk)
            XCTAssertNil(destructive.border)

            let disabledPrimary = KButtonColors.resolve(variant: .primary, isEnabled: false, palette: palette)
            XCTAssertEqual(disabledPrimary.background, palette.disabled)
            XCTAssertEqual(disabledPrimary.foreground, palette.onDisabled)

            let disabledTertiary = KButtonColors.resolve(variant: .tertiary, isEnabled: false, palette: palette)
            XCTAssertEqual(disabledTertiary.background, .clear)
            XCTAssertEqual(disabledTertiary.foreground, palette.onDisabled)
        }
    }

    func testKButtonSizesMatchMobileTokens() {
        XCTAssertEqual(KButtonSize.lg.minHeight, 44.0)
        XCTAssertEqual(KButtonSize.md.minHeight, 36.0)
        XCTAssertEqual(KButtonSize.sm.minHeight, 28.0)
        XCTAssertEqual(KButtonSize.lg.iconSize, .md)
        XCTAssertEqual(KButtonSize.md.iconSize, .md)
        XCTAssertEqual(KButtonSize.sm.iconSize, .sm)
    }

    @MainActor
    func testMultilineButtonAddsVerticalInsetsAtAX3() throws {
        let label = Text(verbatim: "Continue to the shared workspace and review your settings")
        for size in KButtonSize.allCases {
            let width: CGFloat = 240
            let labelImage = try Phase1RenderedView(
                label.koderaTextStyle(size.textStyle)
                    .multilineTextAlignment(.center)
                    .dynamicTypeSize(.accessibility3)
                    .frame(width: width - 2 * size.horizontalPadding)
            )
            let button = try Phase1RenderedView(
                KButton(label, size: size, fullWidth: true, action: {})
                    .dynamicTypeSize(.accessibility3)
                    .frame(width: width)
            )
            XCTAssertGreaterThan(labelImage.height, Int(size.minHeight))
            XCTAssertEqual(CGFloat(button.height - labelImage.height), 2 * KoderaTokens.Space.s1, accuracy: 1)
        }
    }

    func testIconButtonBorderMarksOnlyEnabledSelectionAndMeetsNonTextContrast() throws {
        for theme in KoderaTokens.Theme.allCases {
            let palette = theme.palette
            let selected = KIconButtonColors.resolve(isSelected: true, isEnabled: true, palette: palette)
            let border = try XCTUnwrap(selected.border)
            XCTAssertEqual(border, palette.accentInk)
            for background in [palette.surface, palette.muted] {
                XCTAssertGreaterThanOrEqual(try phase1ContrastRatio(between: border, and: background), 3, theme.rawValue)
            }
            XCTAssertNil(KIconButtonColors.resolve(isSelected: false, isEnabled: true, palette: palette).border)
            XCTAssertNil(KIconButtonColors.resolve(isSelected: true, isEnabled: false, palette: palette).border)
        }
    }

    @MainActor
    func testIconButtonDrawsSelectedBorderOnRoundAndRoundedChrome() throws {
        let theme = KoderaTokens.Theme.dark
        let reference = try Phase1RenderedView(theme.palette.accentInk.frame(width: 1, height: 1))
        for round in [true, false] {
            let image = try Phase1RenderedView(
                KIconButton(.settings, accessibilityLabel: Text(verbatim: "Settings"), isSelected: true, isRound: round) {}
                    .koderaTheme(KoderaTheme(theme: theme)),
                scale: 3
            )
            let inset = (image.height - Int(KoderaTokens.Mobile.Composer.attachSize) * 3) / 2
            XCTAssertEqual(image.pixel(x: image.width / 2, y: inset + 1), reference.pixel(x: 0, y: 0))
        }
    }

    func testKTextFieldStyleMetricsReflectIdleFocusErrorAndDisabledStates() {
        let palette = KoderaTokens.dark

        XCTAssertEqual(
            KTextFieldStyleMetrics.borderColor(isFocused: false, hasError: false, isDisabled: false, palette: palette),
            palette.borderInput
        )
        XCTAssertEqual(
            KTextFieldStyleMetrics.borderColor(isFocused: true, hasError: false, isDisabled: false, palette: palette),
            palette.action
        )
        XCTAssertEqual(
            KTextFieldStyleMetrics.borderColor(isFocused: true, hasError: true, isDisabled: false, palette: palette),
            palette.bad
        )
        XCTAssertEqual(
            KTextFieldStyleMetrics.borderColor(isFocused: true, hasError: true, isDisabled: true, palette: palette),
            palette.borderSoft
        )

        XCTAssertEqual(
            KTextFieldStyleMetrics.borderWidth(isFocused: false, hasError: false, isDisabled: false, displayScale: 3.0),
            1.0 / 3.0,
            accuracy: 0.0001
        )
        XCTAssertEqual(
            KTextFieldStyleMetrics.borderWidth(isFocused: true, hasError: false, isDisabled: false, displayScale: 3.0),
            2.0
        )
        XCTAssertEqual(
            KTextFieldStyleMetrics.borderWidth(isFocused: false, hasError: true, isDisabled: false, displayScale: 3.0),
            2.0
        )
        XCTAssertEqual(
            KTextFieldStyleMetrics.borderWidth(isFocused: true, hasError: true, isDisabled: true, displayScale: 2.0),
            0.5,
            accuracy: 0.0001
        )
    }

    func testKCardResolvesElevationFromEffectiveTheme() {
        let standaloneLight = KCard<EmptyView>.resolvedElevation(kodera: .default, colorScheme: .light)
        XCTAssertEqual(standaloneLight.raised.first?.color, KoderaTokens.ElevationSet.light.raised.first?.color)
        XCTAssertEqual(standaloneLight.raised.first?.spread, -16.0)

        let explicitBlack = KCard<EmptyView>.resolvedElevation(kodera: KoderaTheme(theme: .black), colorScheme: .light)
        XCTAssertEqual(explicitBlack.raised.first?.color, KoderaTokens.ElevationSet.black.raised.first?.color)
    }

    func testKMarkTileEnforcesSizesAndNoir950BrandInvariant() {
        XCTAssertEqual(KMarkTileSize.sm.side, 32.0)
        XCTAssertEqual(KMarkTileSize.md.side, 40.0)
        XCTAssertEqual(KMarkTileSize.lg.side, 64.0)
        XCTAssertEqual(KMarkTileSize.md.cornerRadius, 40.0 * 0.22, accuracy: 0.0001)
        XCTAssertEqual(KMarkTileSize.lg.monogramSide, 64.0 * 0.60, accuracy: 0.0001)

        // Brand invariant (VIS-13): always opaque Noir 950 (#08090A) with onInverse stroke.
        XCTAssertEqual(KMarkTile.tileBackground, KoderaTokens.dark.page)
        XCTAssertEqual(KMarkTile.monogramForeground, KoderaTokens.dark.onInverse)
    }

    @MainActor
    func testBaseKitControlsRenderAcrossThemesAndMarkTileStaysNoir950InLightTheme() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        defer {
            window.isHidden = true
            window.rootViewController = nil
            previous?.makeKeyAndVisible()
        }

        for theme in [KoderaTokens.Theme.dark, .black, .light] {
            let showcase = KitControlsShowcaseView()
                .koderaTheme(KoderaTheme(theme: theme))
                .environment(\.dynamicTypeSize, .accessibility3)
            let host = UIHostingController(rootView: showcase)
            window.rootViewController = host
            window.makeKeyAndVisible()
            host.view.layoutIfNeeded()
            XCTAssertGreaterThan(host.view.bounds.width, 0)
            XCTAssertGreaterThan(host.view.bounds.height, 0)
        }

        // Verify inherited .disabled(true) container renders cleanly across all three interactive controls.
        let disabledHost = UIHostingController(
            rootView: KitControlsShowcaseView()
                .disabled(true)
                .koderaTheme(KoderaTheme(theme: .dark))
        )
        window.rootViewController = disabledHost
        window.makeKeyAndVisible()
        disabledHost.view.layoutIfNeeded()
        XCTAssertGreaterThan(disabledHost.view.bounds.width, 0)

        // Pixel-verify KMarkTile remains opaque Noir 950 (#08090A, RGB 8/9/10, A 255) inside Light theme.
        let container = UIViewController()
        let tileHost = UIHostingController(
            rootView: KMarkTile(size: .lg)
                .koderaTheme(KoderaTheme(theme: .light))
                .environment(\.colorScheme, .light)
        )
        container.addChild(tileHost)
        container.view.addSubview(tileHost.view)
        tileHost.view.frame = CGRect(x: 40, y: 120, width: 64, height: 64)
        tileHost.didMove(toParent: container)
        window.rootViewController = container
        window.makeKeyAndVisible()
        try await Task.sleep(for: .milliseconds(150))

        XCTAssertEqual(tileHost.view.bounds.size, CGSize(width: 64, height: 64))
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let image = UIGraphicsImageRenderer(bounds: tileHost.view.bounds, format: format).image { _ in
            tileHost.view.drawHierarchy(in: tileHost.view.bounds, afterScreenUpdates: true)
        }
        let cgImage = try XCTUnwrap(image.cgImage)
        var rgba = [UInt8](repeating: 0, count: 4)
        let drew = rgba.withUnsafeMutableBytes { rawBuffer -> Bool in
            guard let baseAddress = rawBuffer.baseAddress,
                  let context = CGContext(
                    data: baseAddress,
                    width: 1,
                    height: 1,
                    bitsPerComponent: 8,
                    bytesPerRow: 4,
                    space: CGColorSpaceCreateDeviceRGB(),
                    bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
                  ) else {
                return false
            }
            // Sample inside top-center dark interior (32, 6) of the 64x64 tile (above the 60% monogram).
            context.draw(cgImage, in: CGRect(x: -32, y: -(cgImage.height - 7), width: cgImage.width, height: cgImage.height))
            return true
        }
        XCTAssertTrue(drew)
        XCTAssertEqual(Int(rgba[3]), 255, "Expected opaque Noir 950 tile interior")
        XCTAssertEqual(Int(rgba[0]), 8, accuracy: 2, "Expected Noir 950 R=8 in Light theme, got \(rgba[0])")
        XCTAssertEqual(Int(rgba[1]), 9, accuracy: 2, "Expected Noir 950 G=9 in Light theme, got \(rgba[1])")
        XCTAssertEqual(Int(rgba[2]), 10, accuracy: 2, "Expected Noir 950 B=10 in Light theme, got \(rgba[2])")
    }
}

@MainActor
private struct KitControlsShowcaseView: View {
    @State private var query = "community"
    @State private var bareQuery = ""

    var body: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            KMarkTile(size: .md)
            KCard(isElevated: true) {
                KButton(Text(verbatim: "Continue"), variant: .primary, size: .lg, leadingIcon: .check, fullWidth: true) {}
                KButton(Text(verbatim: "Cancel"), variant: .secondary, size: .md, isLoading: true) {}
                KButton(Text(verbatim: "Remove"), variant: .destructive, size: .sm, isEnabled: false) {}
                KIconButton(.settings, accessibilityLabel: Text(verbatim: "Settings"), isSelected: true, isRound: true) {}
                KTextField(
                    text: $query,
                    label: Text(verbatim: "Workspace"),
                    prompt: Text(verbatim: "Slug"),
                    errorMessage: Text(verbatim: "Not found"),
                    clearLabel: Text(verbatim: "Clear"),
                    onClear: { query = "" }
                )
                KTextField(
                    text: $bareQuery,
                    accessibilityLabel: Text(verbatim: "Search"),
                    prompt: Text(verbatim: "Search")
                )
            }
        }
        .padding(KoderaTokens.Space.s4)
    }
}
