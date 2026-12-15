import SwiftUI
import UIKit
import XCTest
@testable import Kodera

final class Phase1FeedbackIdentityTests: XCTestCase {
    func testKMemberToneMatchesCanonicalWebHashVectors() {
        // Exact vectors derived from apps/web/src/ui/Avatar/Avatar.tsx memberTone().
        let vectors: [(String, KMemberTone)] = [
            ("", .t1),
            ("alice", .t1),
            ("@alice:community.kodera.io", .t4),
            ("camille@kodera.io", .t2),
            ("Élodie Moreau", .t6),
            ("François-Xavier", .t6),
            ("zôÖma", .t1),
            ("🚀user", .t4),
        ]
        for (identity, expected) in vectors {
            XCTAssertEqual(KMemberTone.tone(for: identity), expected, "Tone mismatch for '\(identity)'")
        }

        for theme in [KoderaTokens.Theme.dark, .black, .light] {
            let palette = theme.palette
            for tone in KMemberTone.allCases {
                XCTAssertNotEqual(tone.background(in: palette), tone.foreground(in: palette))
            }
        }
    }

    func testInitialsExtractionMatchesWebRules() {
        XCTAssertEqual(KMemberTone.initials(for: ""), "")
        XCTAssertEqual(KMemberTone.initials(for: "   "), "")
        XCTAssertEqual(KMemberTone.initials(for: "alice"), "A")
        XCTAssertEqual(KMemberTone.initials(for: "Camille Example"), "CE")
        XCTAssertEqual(KMemberTone.initials(for: "Élodie Moreau"), "ÉM")
        XCTAssertEqual(KMemberTone.initials(for: "E\u{0301}lodie Moreau"), "E\u{0301}M")
        XCTAssertEqual(KMemberTone.initials(for: "Jean\tLuc\nPicard"), "JP")
        XCTAssertEqual(KMemberTone.initials(for: "François-Xavier"), "F")
    }

    func testAvatarDefaultAccessibilityUsesNameAndAllowsDecorativeOptOut() {
        XCTAssertNotNil(KAvatar.effectiveAccessibilityLabel(name: "Élodie Moreau", isDecorative: false, explicitLabel: nil))
        XCTAssertNil(KAvatar.effectiveAccessibilityLabel(name: "Élodie Moreau", isDecorative: true, explicitLabel: nil))
        XCTAssertNil(KAvatar.effectiveAccessibilityLabel(name: "   ", isDecorative: false, explicitLabel: nil))
        XCTAssertNotNil(KAvatar.effectiveAccessibilityLabel(name: "", isDecorative: false, explicitLabel: Text(verbatim: "Member")))
        XCTAssertTrue(KBanner.stacksAction(at: .accessibility3))
        XCTAssertFalse(KBanner.stacksAction(at: .large))
    }

    func testAvatarPresenceAndBadgeSizesMatchMobileTokens() {
        XCTAssertEqual(KAvatarSize.xs.side, 20.0)
        XCTAssertEqual(KAvatarSize.sm.side, 24.0)
        XCTAssertEqual(KAvatarSize.md.side, 32.0)
        XCTAssertEqual(KAvatarSize.lg.side, 36.0)
        XCTAssertEqual(KAvatarSize.xl.side, 64.0)
        XCTAssertEqual(KAvatarSize.md.textStyle, .footnote)

        XCTAssertEqual(KPresenceDotSize.sm.side, 10.0)
        XCTAssertEqual(KPresenceDotSize.lg.side, 14.0)

        XCTAssertNil(KBadgeFormatting.label(for: -3))
        XCTAssertNil(KBadgeFormatting.label(for: 0))
        XCTAssertEqual(KBadgeFormatting.label(for: 1), "1")
        XCTAssertEqual(KBadgeFormatting.label(for: 99), "99")
        XCTAssertEqual(KBadgeFormatting.label(for: 100), "99+")
        XCTAssertEqual(KBadgeFormatting.label(for: 420), "99+")
    }

    @MainActor
    func testAvatarMonogramsFitAndKeepTheirSizeAtAX3() throws {
        for size in KAvatarSize.allCases {
            func render(_ name: String, at typeSize: DynamicTypeSize) throws -> Phase1RenderedView {
                try Phase1RenderedView(
                    KAvatar(name: name, size: size)
                        .koderaTheme(KoderaTheme(theme: .dark))
                        .dynamicTypeSize(typeSize)
                )
            }

            let standard = try render("William West", at: .large)
            let enlarged = try render("William West", at: .accessibility3)
            let otherInitial = try render("William Miles", at: .accessibility3)

            XCTAssertEqual(enlarged.width, Int(size.side), size.rawValue)
            XCTAssertEqual(enlarged.height, Int(size.side), size.rawValue)
            XCTAssertNil(enlarged.changedColumns(comparedWith: standard), size.rawValue)
            XCTAssertEqual(enlarged.pixel(x: 0, y: 0).last, 0, size.rawValue)
            XCTAssertNotNil(enlarged.changedColumns(comparedWith: otherInitial), "Second initial missing in \(size)")
        }
    }

    @MainActor
    func testOfflinePresenceHasHollowCenterAndPreservesDotGeometry() throws {
        XCTAssertEqual(KPresenceStatus.allCases.filter(\.usesHollowRing), [.offline])
        for size in KPresenceDotSize.allCases {
            func render(_ status: KPresenceStatus, ringColor: Color = KoderaTokens.dark.surface) throws -> Phase1RenderedView {
                try Phase1RenderedView(
                    KPresenceDot(status: status, ringColor: ringColor, size: size)
                        .koderaTheme(KoderaTheme(theme: .dark))
                )
            }

            let offline = try render(.offline)
            let transparentOffline = try render(.offline, ringColor: .clear)
            let idle = try render(.idle)
            let doNotDisturb = try render(.doNotDisturb)
            let ringWidth = Int(KoderaTokens.Mobile.Presence.ringWidth)
            let side = Int(size.side) + ringWidth * 2
            XCTAssertEqual(offline.width, side)
            XCTAssertEqual(offline.height, side)

            let mid = side / 2
            let outerRing = offline.pixel(x: mid, y: 0)
            XCTAssertEqual(offline.pixel(x: mid, y: mid), outerRing)
            XCTAssertEqual(transparentOffline.pixel(x: mid, y: mid).last, 0)
            XCTAssertNotEqual(offline.pixel(x: mid, y: ringWidth + 1), outerRing)
            XCTAssertNotEqual(idle.pixel(x: mid, y: mid), outerRing)
            XCTAssertNotEqual(doNotDisturb.pixel(x: mid, y: mid), doNotDisturb.pixel(x: mid, y: ringWidth + 1))
        }
    }

    func testBannerTonesAndSkeletonReduceMotionRules() {
        let palette = KoderaTokens.dark
        XCTAssertEqual(KBannerTone.info.colors(in: palette).background, palette.accentSoft)
        XCTAssertEqual(KBannerTone.info.colors(in: palette).foreground, palette.accentInk)
        XCTAssertEqual(KBannerTone.warn.colors(in: palette).background, palette.warnSoft)
        XCTAssertEqual(KBannerTone.warn.colors(in: palette).foreground, palette.warnInk)
        XCTAssertEqual(KBannerTone.error.colors(in: palette).background, palette.badSoft)
        XCTAssertEqual(KBannerTone.error.colors(in: palette).foreground, palette.badInk)
        XCTAssertEqual(KBannerTone.ok.colors(in: palette).background, palette.okSoft)
        XCTAssertEqual(KBannerTone.ok.colors(in: palette).foreground, palette.okInk)

        XCTAssertTrue(KSkeleton.shouldAnimate(reduceMotion: false))
        XCTAssertFalse(KSkeleton.shouldAnimate(reduceMotion: true))
    }

    func testBannerAnnouncementsDefaultToWarningsAndErrorsAndRespectOverrides() {
        for tone in KBannerTone.allCases {
            XCTAssertEqual(
                KBanner.shouldAnnounce(tone: tone, announcementText: "Connection lost", announcesOnAppear: nil),
                tone == .warn || tone == .error
            )
            XCTAssertTrue(KBanner.shouldAnnounce(tone: tone, announcementText: "Updated", announcesOnAppear: true))
            XCTAssertFalse(KBanner.shouldAnnounce(tone: tone, announcementText: "Updated", announcesOnAppear: false))
            for blank in [nil, "", " \n\t"] {
                XCTAssertFalse(KBanner.shouldAnnounce(tone: tone, announcementText: blank, announcesOnAppear: true))
            }
        }
    }

    @MainActor
    func testFeedbackAndIdentityComponentsRenderAcrossThemesAndReduceMotion() throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        defer {
            window.isHidden = true
            window.rootViewController = nil
            previous?.makeKeyAndVisible()
        }

        for theme in [KoderaTokens.Theme.dark, .black, .light] {
            let host = UIHostingController(
                rootView: FeedbackIdentityShowcaseView()
                    .koderaTheme(KoderaTheme(theme: theme))
                    .environment(\.dynamicTypeSize, .accessibility3)
            )
            window.rootViewController = host
            window.makeKeyAndVisible()
            host.view.layoutIfNeeded()
            XCTAssertGreaterThan(host.view.bounds.width, 0)
            XCTAssertGreaterThan(host.view.bounds.height, 0)
        }
    }
}

@MainActor
private struct FeedbackIdentityShowcaseView: View {
    var body: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            HStack(spacing: KoderaTokens.Space.s2) {
                KAvatar(name: "Élodie Moreau", identity: "Élodie Moreau", size: .md)
                    .overlay(alignment: .bottomTrailing) {
                        KPresenceDot(status: .online, ringColor: KoderaTokens.dark.surface)
                    }
                KAvatar(name: "Admin", size: .sm, variant: .admin)
                KAvatar(name: "Pending", size: .lg, variant: .pending)
                KAvatar(name: "", size: .xs, isAnonymous: true)
                KPresenceDot(status: .doNotDisturb, ringColor: KoderaTokens.dark.surface, size: .lg)
                KUnreadDot()
                KMentionBadge(count: 142)
                KMentionBadge(count: 0)
            }
            KBanner(Text(verbatim: "Offline mode"), tone: .warn, actionLabel: Text(verbatim: "Retry"), onAction: {})
            KBanner(Text(verbatim: "Synced"), tone: .ok)
            KSkeleton(width: 160, reduceMotionOverride: true)
            KSkeleton(reduceMotionOverride: false)
            KEmptyState(
                icon: .chat,
                title: Text(verbatim: "No messages yet"),
                message: Text(verbatim: "Start the conversation."),
                actionLabel: Text(verbatim: "Send"),
                onAction: {}
            )
        }
        .padding(KoderaTokens.Space.s4)
    }
}
