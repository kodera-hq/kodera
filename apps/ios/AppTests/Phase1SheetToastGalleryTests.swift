import SwiftUI
import UIKit
import XCTest
@testable import Kodera

final class Phase1SheetToastGalleryTests: XCTestCase {
    func testToastToneColorsMeetWCAGAAContrastAcrossAllFiveThemes() throws {
        for theme in KoderaTokens.Theme.allCases {
            let palette = theme.palette

            for tone in KToastTone.allCases {
                let colors = KToastColors.resolve(tone: tone, palette: palette)
                let ratio = try phase1ContrastRatio(between: colors.foreground, and: colors.background)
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

    @MainActor
    func testBannerAndToastAnnounceAppearanceAndInPlaceMessageUpdates() async throws {
        let messages = FeedbackAnnouncementMessages()
        let appeared = expectation(description: "Banner and toast announce the initial message")
        appeared.expectedFulfillmentCount = 2
        let updated = expectation(description: "Banner and toast announce the updated message")
        updated.expectedFulfillmentCount = 2
        let unexpected = expectation(description: "Blank and disabled announcements are suppressed")
        unexpected.isInverted = true
        var bannerTexts: [String] = []
        var toastTexts: [String] = []

        let fixture = FeedbackAnnouncementView(messages: messages)
            .environment(\.postAccessibilityAnnouncement, { argument in
                let text: String
                if let banner = argument as? NSAttributedString {
                    text = banner.string
                    XCTAssertEqual(banner.attribute(.accessibilitySpeechQueueAnnouncement, at: 0, effectiveRange: nil) as? Bool, true)
                    bannerTexts.append(text)
                } else if let toast = argument as? String {
                    text = toast
                    toastTexts.append(text)
                } else {
                    XCTFail("Unexpected announcement argument")
                    return
                }

                switch text {
                case "Connection interrupted": appeared.fulfill()
                case "Connection restored": updated.fulfill()
                default: unexpected.fulfill()
                }
            })

        try await withPhase1HostedView(fixture) { _ in
            let appearance = await XCTWaiter.fulfillment(of: [appeared], timeout: 2)
            XCTAssertEqual(appearance, .completed)
            messages.text = "Connection restored"
            let update = await XCTWaiter.fulfillment(of: [updated], timeout: 2)
            XCTAssertEqual(update, .completed)
            messages.text = " \n"
            let silence = await XCTWaiter.fulfillment(of: [unexpected], timeout: 0.2)
            XCTAssertEqual(silence, .completed)
            XCTAssertEqual(bannerTexts, ["Connection interrupted", "Connection restored"])
            XCTAssertEqual(toastTexts, ["Connection interrupted", "Connection restored"])
        }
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
    func testGalleryToastTransactionDisablesAnimationWithReduceMotion() async throws {
        for reduceMotion in [false, true] {
            let probe = GalleryToastAnimationProbe()
            defer { probe.toggle = nil }
            let changed = expectation(description: "Gallery toast visibility changed")
            var receivedUpdate = false
            let fixture = GalleryToastAnimationFixture(probe: probe, reduceMotion: reduceMotion) { animation in
                guard !receivedUpdate else { return }
                receivedUpdate = true
                XCTAssertEqual(animation == nil, reduceMotion)
                changed.fulfill()
            }

            try await withPhase1HostedView(fixture) { _ in
                let ready = await XCTWaiter.fulfillment(of: [probe.ready], timeout: 2)
                XCTAssertEqual(ready, .completed)
                let toggle = try XCTUnwrap(probe.toggle)
                toggle()
                let result = await XCTWaiter.fulfillment(of: [changed], timeout: 2)
                XCTAssertEqual(result, .completed)
            }
        }
    }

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

@MainActor
private final class FeedbackAnnouncementMessages: ObservableObject {
    @Published var text = "Connection interrupted"
}

private struct FeedbackAnnouncementView: View {
    @ObservedObject var messages: FeedbackAnnouncementMessages

    var body: some View {
        VStack {
            KBanner(messages.text, tone: .warn)
            KToast(message: messages.text)
            KBanner(
                Text(verbatim: messages.text),
                tone: .error,
                announcementText: "Suppressed banner: " + messages.text,
                announcesOnAppear: false
            )
            KToast(message: "Suppressed toast: " + messages.text, announcesOnAppear: false)
        }
    }
}

#if DEBUG
@MainActor
private final class GalleryToastAnimationProbe {
    let ready = XCTestExpectation(description: "Gallery toast toggle is ready")
    var toggle: (() -> Void)?
}

private struct GalleryToastAnimationFixture: View {
    @State private var showsToast = false
    let probe: GalleryToastAnimationProbe
    let reduceMotion: Bool
    let onShow: (Animation?) -> Void

    var body: some View {
        GalleryToastTransactionView(showsToast: showsToast, onShow: onShow)
            .onAppear {
                probe.toggle = {
                    KitGalleryView.animateToast(reduceMotion: reduceMotion) { showsToast.toggle() }
                }
                probe.ready.fulfill()
            }
    }
}

private struct GalleryToastTransactionView: UIViewRepresentable {
    let showsToast: Bool
    let onShow: (Animation?) -> Void

    func makeUIView(context: Context) -> UIView { UIView() }

    func updateUIView(_ uiView: UIView, context: Context) {
        if showsToast {
            onShow(context.transaction.animation)
        }
    }
}
#endif
