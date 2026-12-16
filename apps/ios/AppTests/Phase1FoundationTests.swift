import SwiftUI
import UIKit
import XCTest
@testable import Kodera

final class Phase1FoundationTests: XCTestCase {
    func testThemePreferenceDefaultsToDarkAndResolvesAllSystemSchemes() {
        XCTAssertEqual(ThemePreference.defaultPreference, .dark)
        XCTAssertEqual(ThemePreference(storedValue: nil), .dark)
        XCTAssertEqual(ThemePreference(storedValue: "unknown"), .dark)
        XCTAssertEqual(ThemePreference(storedValue: "black"), .black)
        XCTAssertEqual(ThemePreference(storedValue: "light"), .light)
        XCTAssertEqual(ThemePreference(storedValue: "system"), .system)

        XCTAssertEqual(ThemePreference.dark.resolveTheme(systemColorScheme: .light), .dark)
        XCTAssertEqual(ThemePreference.dark.resolveTheme(systemColorScheme: .dark), .dark)
        XCTAssertEqual(ThemePreference.black.resolveTheme(systemColorScheme: .light), .black)
        XCTAssertEqual(ThemePreference.black.resolveTheme(systemColorScheme: .dark), .black)
        XCTAssertEqual(ThemePreference.light.resolveTheme(systemColorScheme: .light), .light)
        XCTAssertEqual(ThemePreference.light.resolveTheme(systemColorScheme: .dark), .light)
        XCTAssertEqual(ThemePreference.system.resolveTheme(systemColorScheme: .light), .light)
        XCTAssertEqual(ThemePreference.system.resolveTheme(systemColorScheme: .dark), .dark)

        XCTAssertEqual(ThemePreference.dark.preferredColorScheme, .dark)
        XCTAssertEqual(ThemePreference.black.preferredColorScheme, .dark)
        XCTAssertEqual(ThemePreference.light.preferredColorScheme, .light)
        XCTAssertNil(ThemePreference.system.preferredColorScheme)
    }

    func testKoderaThemeWiresPaletteMaterialsElevationAndMetrics() {
        let dark = KoderaTheme(theme: .dark)
        let black = KoderaTheme(theme: .black)
        let light = KoderaTheme(theme: .light)

        XCTAssertEqual(KoderaTheme.default.theme, KoderaTokens.Theme.defaultTheme)
        XCTAssertFalse(KoderaTheme.default.isExplicit)
        XCTAssertTrue(black.isExplicit)
        XCTAssertEqual(KoderaTheme.default.resolvedPalette(for: .light).page, KoderaTokens.light.page)
        XCTAssertEqual(black.resolvedPalette(for: .dark).page, KoderaTokens.black.page)
        XCTAssertEqual(black.resolvedPalette(for: .light).page, KoderaTokens.black.page)
        XCTAssertEqual(dark.palette.page, KoderaTokens.dark.page)
        XCTAssertEqual(light.palette.page, KoderaTokens.light.page)
        XCTAssertNotEqual(dark.palette.page, black.palette.page)

        for variant in [KoderaTokens.Theme.light, .dark, .black, .ciel, .cielNuit] {
            let resolved = KoderaTheme(theme: variant)
            XCTAssertFalse(resolved.elevation.raised.isEmpty)
            XCTAssertFalse(resolved.elevation.overlay.isEmpty)
            XCTAssertFalse(resolved.elevation.drawer.isEmpty)
            XCTAssertFalse(resolved.elevation.dialog.isEmpty)
        }

        XCTAssertEqual(dark.metrics.iconSM, KoderaTokens.Mobile.Icon.sm)
        XCTAssertEqual(dark.metrics.iconMD, KoderaTokens.Mobile.Icon.md)
        XCTAssertEqual(dark.metrics.iconLG, KoderaTokens.Mobile.Icon.lg)
        XCTAssertEqual(dark.metrics.iconXL, KoderaTokens.Mobile.Icon.xl)
        XCTAssertEqual(dark.metrics.hitTargetMinimum, KoderaTokens.Mobile.HitTarget.minimum)
        XCTAssertEqual(dark.metrics.hairline(displayScale: 3.0), 1.0 / 3.0, accuracy: 0.0001)
    }

    func testKoderaMotionRespectsReduceMotion() {
        XCTAssertNil(KoderaMotion.timingCurve(reduceMotion: true))
        XCTAssertNotNil(KoderaMotion.timingCurve(reduceMotion: false))
        XCTAssertNil(KoderaMotion.snappy(reduceMotion: true))
        XCTAssertNotNil(KoderaMotion.snappy(reduceMotion: false))
        XCTAssertNil(KoderaMotion.gentle(reduceMotion: true))
        XCTAssertNotNil(KoderaMotion.gentle(reduceMotion: false))
    }

    func testKIconRegistryResolvesEverySFSymbolAndHitTargetClampsMinimum() {
        XCTAssertEqual(KIconName.allCases.count, 30)
        for icon in KIconName.allCases {
            XCTAssertNotNil(
                UIImage(systemName: icon.systemName),
                "Missing iOS 16 SF Symbol '\(icon.systemName)' for KIconName.\(icon.rawValue)"
            )
        }

        XCTAssertEqual(KIconSize.sm.points, KoderaTokens.Mobile.Icon.sm)
        XCTAssertEqual(KIconSize.md.points, KoderaTokens.Mobile.Icon.md)
        XCTAssertEqual(KIconSize.lg.points, KoderaTokens.Mobile.Icon.lg)
        XCTAssertEqual(KIconSize.xl.points, KoderaTokens.Mobile.Icon.xl)

        // Callers can request a larger target, never smaller than the 44 pt token minimum.
        XCTAssertEqual(KHitTargetModifier().minimumSize, KoderaTokens.Mobile.HitTarget.minimum)
        XCTAssertEqual(KHitTargetModifier(minimumSize: 24).minimumSize, KoderaTokens.Mobile.HitTarget.minimum)
        XCTAssertEqual(KHitTargetModifier(minimumSize: 52).minimumSize, 52.0)
    }

    func testKoderaTextStyleScalesTrackingAndLineSpacingWithDynamicType() {
        XCTAssertEqual(KoderaTextStyle.allCases.count, 12)
        let allowedAssets: Set<String> = [
            FontAssets.sansRegular,
            FontAssets.sansMedium,
            FontAssets.sansSemibold,
            FontAssets.sansBold,
            FontAssets.monoRegular,
        ]
        for style in KoderaTextStyle.allCases {
            let asset = NativeTypography.assetName(for: style.token)
            XCTAssertTrue(allowedAssets.contains(asset), "Unexpected font asset '\(asset)' for \(style.rawValue)")
            let base = style.scaledMetrics(for: .large)
            let ax3 = style.scaledMetrics(for: .accessibility3)
            XCTAssertGreaterThan(base.scaledPointSize, 0)
            XCTAssertGreaterThan(ax3.scaledPointSize, base.scaledPointSize)
            XCTAssertGreaterThanOrEqual(base.lineSpacing, 0)
            XCTAssertGreaterThanOrEqual(ax3.lineSpacing, 0)

            for (label, m) in [("large", base), ("ax3", ax3)] {
                let target = m.scaledPointSize * style.token.lineHeight
                if style == .largeTitle {
                    // iOS 16 SwiftUI lineSpacing cannot compress below Core Text's intrinsic font lineHeight
                    // (bundled Inter-SemiBold 30 pt = 36.30 pt vs 34 pt largeTitle target).
                    XCTAssertGreaterThan(m.naturalLineHeight, target, "Expected largeTitle Core Text floor at \(label)")
                    XCTAssertEqual(m.lineSpacing, 0, accuracy: 0.0001)
                } else {
                    XCTAssertEqual(
                        m.naturalLineHeight + m.lineSpacing,
                        target,
                        accuracy: 0.01,
                        "Expected exact line height for \(style.rawValue) at \(label)"
                    )
                }
            }
        }

        let sectionBase = KoderaTextStyle.sectionLabel.scaledMetrics(for: .large)
        let sectionAX3 = KoderaTextStyle.sectionLabel.scaledMetrics(for: .accessibility3)
        XCTAssertGreaterThan(sectionAX3.tracking, sectionBase.tracking)
        XCTAssertEqual(
            sectionBase.tracking,
            KoderaTextStyle.sectionLabel.token.tracking.points(for: sectionBase.scaledPointSize),
            accuracy: 0.0001
        )
        XCTAssertEqual(NativeTypography.assetName(for: KoderaTextStyle.mono.token), FontAssets.monoRegular)
        XCTAssertEqual(NativeTypography.assetName(for: KoderaTextStyle.monoCaption.token), FontAssets.monoRegular)
        XCTAssertEqual(NativeTypography.assetName(for: KoderaTextStyle.callout.token), FontAssets.sansMedium)
        XCTAssertEqual(NativeTypography.assetName(for: KoderaTextStyle.author.token), FontAssets.sansSemibold)
    }

    @MainActor
    func testEnvironmentKeyKoderaAndBlackPreferencePropagateThroughRootView() async throws {
        var values = EnvironmentValues()
        XCTAssertEqual(values.kodera.theme, .dark)
        XCTAssertFalse(values.kodera.isExplicit)
        values.kodera = KoderaTheme(theme: .black)
        XCTAssertEqual(values.kodera.theme, .black)
        XCTAssertEqual(values.kodera.palette.page, KoderaTokens.black.page)

        // Prove that setting ThemePreference.black in isolated UserDefaults propagates
        // true OLED black (#000000) through RootView into OrganisationEntryView (signed out)
        // and SignedInView (signed in), distinct from standard dark (#08090A).
        for signedIn in [false, true] {
            let blackPixel = try await sampleRootTopLeftPixel(signedIn: signedIn, preference: .black)
            let darkPixel = try await sampleRootTopLeftPixel(signedIn: signedIn, preference: .dark)
            XCTAssertEqual(blackPixel.r, 0, accuracy: 1, "Expected OLED black page (R=0) for signedIn=\(signedIn)")
            XCTAssertEqual(blackPixel.g, 0, accuracy: 1, "Expected OLED black page (G=0) for signedIn=\(signedIn)")
            XCTAssertEqual(blackPixel.b, 0, accuracy: 1, "Expected OLED black page (B=0) for signedIn=\(signedIn)")
            XCTAssertGreaterThan(darkPixel.b, blackPixel.b, "Dark page (#08090A) must stay distinct from black (#000000)")
        }
    }

    @MainActor
    private func sampleRootTopLeftPixel(
        signedIn: Bool,
        preference: ThemePreference
    ) async throws -> (r: Int, g: Int, b: Int) {
        let fixture = try RootAppearanceFixture(signedIn: signedIn)
        defer { fixture.cleanUp() }
        fixture.defaults.set(preference.rawValue, forKey: ThemePreference.storageKey)
        await fixture.start()

        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        window.overrideUserInterfaceStyle = .light
        let host = UIHostingController(
            rootView: RootView(session: fixture.session)
                .defaultAppStorage(fixture.defaults)
                .environment(\.scenePhase, .active)
                .environment(\.locale, Locale(identifier: "en"))
        )
        window.rootViewController = host
        window.makeKeyAndVisible()
        defer {
            window.isHidden = true
            window.rootViewController = nil
            previous?.makeKeyAndVisible()
        }
        try await Task.sleep(for: .milliseconds(700))
        fixture.publishWorkspace()
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertEqual(host.traitCollection.userInterfaceStyle, .dark)

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let image = UIGraphicsImageRenderer(bounds: host.view.bounds, format: format).image { _ in
            host.view.drawHierarchy(in: host.view.bounds, afterScreenUpdates: true)
        }
        let cgImage = try XCTUnwrap(image.cgImage)
        var rgba = [UInt8](repeating: 0, count: 4)
        let context = try XCTUnwrap(CGContext(
            data: &rgba,
            width: 1,
            height: 1,
            bitsPerComponent: 8,
            bytesPerRow: 4,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ))
        context.draw(cgImage, in: CGRect(x: -2, y: -(cgImage.height - 3), width: cgImage.width, height: cgImage.height))
        return (Int(rgba[0]), Int(rgba[1]), Int(rgba[2]))
    }
}

struct Phase1RenderedView {
    let width: Int
    let height: Int
    private let pixels: [UInt8]

    @MainActor
    init(_ view: some View, scale: CGFloat = 1) throws {
        let renderer = ImageRenderer(content: view)
        renderer.scale = scale
        let image = try XCTUnwrap(renderer.cgImage)
        let width = image.width
        let height = image.height
        let colorSpace = try XCTUnwrap(CGColorSpace(name: CGColorSpace.sRGB))
        var pixels = [UInt8](repeating: 0, count: width * height * 4)
        try pixels.withUnsafeMutableBytes { bytes in
            let context = try XCTUnwrap(CGContext(
                data: bytes.baseAddress,
                width: width,
                height: height,
                bitsPerComponent: 8,
                bytesPerRow: width * 4,
                space: colorSpace,
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
            ))
            context.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
        }
        self.width = width
        self.height = height
        self.pixels = pixels
    }

    func pixel(x: Int, y: Int) -> ArraySlice<UInt8> {
        let offset = (y * width + x) * 4
        return pixels[offset..<(offset + 4)]
    }

    func changedColumns(comparedWith other: Self) -> ClosedRange<Int>? {
        guard width == other.width, height == other.height else { return nil }
        let changed = (0..<width).filter { x in
            (0..<height).contains { y in pixel(x: x, y: y) != other.pixel(x: x, y: y) }
        }
        guard let first = changed.first, let last = changed.last else { return nil }
        return first...last
    }
}

@MainActor
func withPhase1HostedView<Content: View>(
    _ content: Content,
    test: @MainActor (UIHostingController<Content>) async throws -> Void
) async throws {
    let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
    let previous = scene.windows.first(where: \.isKeyWindow)
    let host = UIHostingController(rootView: content)
    let window = UIWindow(windowScene: scene)
    defer {
        window.isHidden = true
        window.rootViewController = nil
        previous?.makeKeyAndVisible()
    }

    window.rootViewController = host
    window.makeKeyAndVisible()
    host.view.layoutIfNeeded()
    try await test(host)
}

func phase1ContrastRatio(between first: Color, and second: Color) throws -> Double {
    func relativeLuminance(_ color: Color) throws -> Double {
        let uiColor = UIColor(color)
        var red: CGFloat = 0
        var green: CGFloat = 0
        var blue: CGFloat = 0
        var alpha: CGFloat = 0
        guard uiColor.getRed(&red, green: &green, blue: &blue, alpha: &alpha) else {
            throw XCTSkip("Could not extract sRGB components")
        }
        func linearize(_ channel: CGFloat) -> Double {
            let value = Double(channel)
            return value <= 0.04045 ? value / 12.92 : pow((value + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * linearize(red) + 0.7152 * linearize(green) + 0.0722 * linearize(blue)
    }

    let l1 = try relativeLuminance(first)
    let l2 = try relativeLuminance(second)
    return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
}
