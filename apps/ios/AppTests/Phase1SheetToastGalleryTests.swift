import SwiftUI
import UIKit
import XCTest
@testable import Kodera

final class Phase1SheetToastGalleryTests: XCTestCase {
    private func contrastRatio(between first: Color, and second: Color) throws -> Double {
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

    func testToastToneColorsMeetWCAGAAContrastAcrossAllFiveThemes() throws {
        for theme in KoderaTokens.Theme.allCases {
            let palette = theme.palette

            for tone in KToastTone.allCases {
                let colors = KToastColors.resolve(tone: tone, palette: palette)
                let ratio = try contrastRatio(between: colors.foreground, and: colors.background)
                XCTAssertGreaterThanOrEqual(
                    ratio,
                    4.5,
                    "KToast \(tone.rawValue) in \(theme.rawValue) failed WCAG AA text contrast: \(ratio)"
                )
            }

            let neutral = KToastColors.resolve(tone: .neutral, palette: palette)
            XCTAssertEqual(neutral.background, palette.inverse)
            XCTAssertEqual(neutral.foreground, palette.onInverse)

            let ok = KToastColors.resolve(tone: .ok, palette: palette)
            XCTAssertEqual(ok.background, palette.okSoft)
            XCTAssertEqual(ok.foreground, palette.okInk)
            XCTAssertEqual(ok.border, palette.okBorder)

            let warn = KToastColors.resolve(tone: .warn, palette: palette)
            XCTAssertEqual(warn.background, palette.warnSoft)
            XCTAssertEqual(warn.foreground, palette.warnInk)

            let error = KToastColors.resolve(tone: .error, palette: palette)
            XCTAssertEqual(error.background, palette.badSoft)
            XCTAssertEqual(error.foreground, palette.badInk)
        }
    }

    func testToastHelpersEnforceBlankActionGuardReduceMotionAndAXStacking() {
        XCTAssertFalse(KToast.showsAction(actionLabel: nil, hasHandler: true))
        XCTAssertFalse(KToast.showsAction(actionLabel: "   ", hasHandler: true))
        XCTAssertFalse(KToast.showsAction(actionLabel: "Annuler", hasHandler: false))
        XCTAssertTrue(KToast.showsAction(actionLabel: "Annuler", hasHandler: true))

        XCTAssertTrue(KToast.usesSlideTransition(reduceMotion: false))
        XCTAssertFalse(KToast.usesSlideTransition(reduceMotion: true))

        XCTAssertFalse(KToast.stacksAction(at: .large))
        XCTAssertTrue(KToast.stacksAction(at: .accessibility3))
    }

    func testSheetDetentsAndAXScrollableHeaderPolicy() {
        XCTAssertEqual(KSheetDetent.medium.presentationDetent, .medium)
        XCTAssertEqual(KSheetDetent.large.presentationDetent, .large)
        XCTAssertEqual(KSheetDetent.fraction(0.05).presentationDetent, .fraction(0.2))
        XCTAssertEqual(KSheetDetent.fraction(1.5).presentationDetent, .fraction(1.0))
        XCTAssertEqual(KSheetDetent.fraction(0.6).presentationDetent, .fraction(0.6))

        XCTAssertFalse(KSheetContainer<EmptyView>.scrollsHeader(at: .large, availableHeight: 400))
        XCTAssertTrue(KSheetContainer<EmptyView>.scrollsHeader(at: .large, availableHeight: 180))
        XCTAssertTrue(KSheetContainer<EmptyView>.scrollsHeader(at: .accessibility3, availableHeight: 600))
    }

    @MainActor
    func testToastAndSheetReflowCleanlyAtAX3OnNarrowWidth() throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        defer {
            window.isHidden = true
            window.rootViewController = nil
            previous?.makeKeyAndVisible()
        }

        let toast = KToast(
            message: "La connexion a été interrompue pendant la synchronisation de vos messages.",
            tone: .warn,
            actionLabel: "Réessayer maintenant",
            onAction: {},
            onDismiss: {},
            announcesOnAppear: false
        )
        .koderaTheme(KoderaTheme(theme: .dark))

        let standardHost = UIHostingController(rootView: toast.environment(\.dynamicTypeSize, .large))
        let ax3Host = UIHostingController(rootView: toast.environment(\.dynamicTypeSize, .accessibility3))

        let targetSize = CGSize(width: 320, height: UIView.layoutFittingExpandedSize.height)
        window.rootViewController = standardHost
        window.makeKeyAndVisible()
        let standardHeight = standardHost.sizeThatFits(in: targetSize).height

        window.rootViewController = ax3Host
        window.makeKeyAndVisible()
        let ax3Height = ax3Host.sizeThatFits(in: targetSize).height

        XCTAssertGreaterThanOrEqual(standardHeight, KoderaTokens.Mobile.HitTarget.minimum)
        XCTAssertGreaterThan(ax3Height, standardHeight)

        // Medium-detent constrained sheet at 320x380 pt with long AX3 header keeps body scrollable.
        let container = UIViewController()
        let sheetHost = UIHostingController(
            rootView: KSheetContainer(
                title: "Paramètres avancés de votre espace communautaire partagé",
                subtitle: "Vérifiez les options d'invitation et de visibilité avant de partager le lien avec de nouveaux membres.",
                onDismiss: {}
            ) {
                KButton(Text(verbatim: "Partager le lien"), variant: .primary, fullWidth: true, action: {})
            }
            .koderaTheme(KoderaTheme(theme: .dark))
            .environment(\.dynamicTypeSize, .accessibility3)
        )
        container.addChild(sheetHost)
        container.view.addSubview(sheetHost.view)
        sheetHost.view.frame = CGRect(x: 0, y: 120, width: 320, height: 380)
        sheetHost.didMove(toParent: container)

        window.rootViewController = container
        window.makeKeyAndVisible()
        container.view.layoutIfNeeded()
        sheetHost.view.layoutIfNeeded()

        XCTAssertEqual(sheetHost.view.bounds.width, 320, accuracy: 0.5)
        XCTAssertEqual(sheetHost.view.bounds.height, 380, accuracy: 0.5)

        func firstScrollView(in view: UIView) -> UIScrollView? {
            if let scrollView = view as? UIScrollView { return scrollView }
            for subview in view.subviews {
                if let match = firstScrollView(in: subview) { return match }
            }
            return nil
        }
        let scrollView = try XCTUnwrap(firstScrollView(in: sheetHost.view))
        XCTAssertGreaterThanOrEqual(
            scrollView.bounds.height,
            240,
            "At AX3 in a 380pt medium detent, scrolling the header must leave a usable >=240pt scroll viewport"
        )

        // Compact fractional detent (320x180 pt) at standard .large text size also scrolls the header.
        let compactContainer = UIViewController()
        let compactHost = UIHostingController(
            rootView: KSheetContainer(
                title: "Paramètres avancés de votre espace communautaire partagé",
                subtitle: "Vérifiez les options d'invitation et de visibilité avant de partager le lien avec de nouveaux membres.",
                onDismiss: {}
            ) {
                KButton(Text(verbatim: "Partager le lien"), variant: .primary, fullWidth: true, action: {})
            }
            .koderaTheme(KoderaTheme(theme: .dark))
            .environment(\.dynamicTypeSize, .large)
        )
        compactContainer.addChild(compactHost)
        compactContainer.view.addSubview(compactHost.view)
        compactHost.view.frame = CGRect(x: 0, y: 120, width: 320, height: 180)
        compactHost.didMove(toParent: compactContainer)

        window.rootViewController = compactContainer
        window.makeKeyAndVisible()
        compactContainer.view.layoutIfNeeded()
        compactHost.view.layoutIfNeeded()

        let compactScrollView = try XCTUnwrap(firstScrollView(in: compactHost.view))
        XCTAssertGreaterThanOrEqual(
            compactScrollView.bounds.height,
            100,
            "At standard text size in a compact 180pt detent, scrolling the header must keep body reachable"
        )
    }

    #if DEBUG
    @MainActor
    func testDebugKitGalleryRendersAcrossDarkBlackLightAndAX3() throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        defer {
            window.isHidden = true
            window.rootViewController = nil
            previous?.makeKeyAndVisible()
        }

        for theme in KitGalleryView.previewThemes {
            for dynamicType in [DynamicTypeSize.large, .accessibility3] {
                let galleryHost = UIHostingController(
                    rootView: NavigationStack {
                        KitGalleryView(initialTheme: theme)
                    }
                    .environment(\.dynamicTypeSize, dynamicType)
                )
                window.rootViewController = galleryHost
                window.makeKeyAndVisible()
                galleryHost.view.layoutIfNeeded()
                XCTAssertGreaterThan(galleryHost.view.bounds.width, 0)
                XCTAssertGreaterThan(galleryHost.view.bounds.height, 0)
            }
        }
    }
    #endif
}
