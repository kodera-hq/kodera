import SwiftUI
import UIKit
import XCTest
@testable import Kodera

final class Phase1ListPrimitivesTests: XCTestCase {
    func testChannelKindsMapToExpectedSemanticIconsAndAccessibilityKeys() {
        XCTAssertEqual(KChannelKind.text.icon, .hash)
        XCTAssertEqual(KChannelKind.privateText.icon, .lock)
        XCTAssertEqual(KChannelKind.readOnly.icon, .lock)
        XCTAssertEqual(KChannelKind.voice.icon, .speaker)
        XCTAssertEqual(KChannelKind.aroundMe.icon, .aroundMe)

        XCTAssertNil(KChannelKind.text.accessibilityKey)
        XCTAssertNil(KChannelKind.aroundMe.accessibilityKey)
        XCTAssertEqual(KChannelKind.privateText.accessibilityKey, "kit.channel.private")
        XCTAssertEqual(KChannelKind.readOnly.accessibilityKey, "kit.channel.read_only")
        XCTAssertEqual(KChannelKind.voice.accessibilityKey, "kit.channel.voice")
    }

    func testChannelRowColorSelectionMarkerAndIndicatorStateResolution() {
        for theme in [KoderaTokens.Theme.dark, .black, .light] {
            let palette = theme.palette

            let idle = KChannelRowColors.resolve(
                isUnread: false,
                mentionCount: 0,
                isSelected: false,
                isMuted: false,
                isVoiceSoon: false,
                palette: palette
            )
            XCTAssertEqual(idle.background, .clear)
            XCTAssertNil(idle.selectionIndicator)
            XCTAssertEqual(idle.title, palette.ink2)
            XCTAssertEqual(idle.icon, palette.ink3)
            XCTAssertFalse(idle.usesEmphasizedWeight)
            XCTAssertFalse(idle.showsUnreadDot)
            XCTAssertFalse(idle.showsMentionBadge)

            let unread = KChannelRowColors.resolve(
                isUnread: true,
                mentionCount: 0,
                isSelected: false,
                isMuted: false,
                isVoiceSoon: false,
                palette: palette
            )
            XCTAssertNil(unread.selectionIndicator)
            XCTAssertEqual(unread.title, palette.ink)
            XCTAssertTrue(unread.usesEmphasizedWeight)
            XCTAssertTrue(unread.showsUnreadDot)
            XCTAssertFalse(unread.showsMentionBadge)

            let mention = KChannelRowColors.resolve(
                isUnread: true,
                mentionCount: 7,
                isSelected: false,
                isMuted: false,
                isVoiceSoon: false,
                palette: palette
            )
            XCTAssertEqual(mention.title, palette.ink)
            XCTAssertTrue(mention.usesEmphasizedWeight)
            XCTAssertFalse(mention.showsUnreadDot)
            XCTAssertTrue(mention.showsMentionBadge)

            let mutedUnread = KChannelRowColors.resolve(
                isUnread: true,
                mentionCount: 0,
                isSelected: false,
                isMuted: true,
                isVoiceSoon: false,
                palette: palette
            )
            XCTAssertEqual(mutedUnread.title, palette.ink3)
            XCTAssertEqual(mutedUnread.icon, palette.ink4)
            XCTAssertFalse(mutedUnread.usesEmphasizedWeight)
            XCTAssertFalse(mutedUnread.showsUnreadDot)
            XCTAssertFalse(mutedUnread.showsMentionBadge)

            let mutedMention = KChannelRowColors.resolve(
                isUnread: true,
                mentionCount: 2,
                isSelected: false,
                isMuted: true,
                isVoiceSoon: false,
                palette: palette
            )
            XCTAssertTrue(mutedMention.showsMentionBadge)
            XCTAssertTrue(mutedMention.usesEmphasizedWeight)

            let selected = KChannelRowColors.resolve(
                isUnread: false,
                mentionCount: 0,
                isSelected: true,
                isMuted: false,
                isVoiceSoon: false,
                palette: palette
            )
            XCTAssertEqual(selected.background, palette.muted)
            XCTAssertEqual(selected.selectionIndicator, palette.ink)
            XCTAssertEqual(selected.title, palette.ink)
            XCTAssertEqual(selected.icon, palette.ink)
            XCTAssertTrue(selected.usesEmphasizedWeight)

            let voiceSoon = KChannelRowColors.resolve(
                isUnread: true,
                mentionCount: 3,
                isSelected: false,
                isMuted: false,
                isVoiceSoon: true,
                palette: palette
            )
            XCTAssertEqual(voiceSoon.title, palette.ink3)
            XCTAssertFalse(voiceSoon.showsUnreadDot)
            XCTAssertFalse(voiceSoon.showsMentionBadge)
            XCTAssertFalse(voiceSoon.usesEmphasizedWeight)
        }
    }

    func testChannelRowAccessibilityPreservesAllStatesAndTrailingPillInvariants() {
        let palette = KoderaTokens.dark

        // Muted channel with unread + mentions preserves kind, mentions, unread, AND muted states.
        let mutedMentionColors = KChannelRowColors.resolve(
            isUnread: true,
            mentionCount: 3,
            isSelected: false,
            isMuted: true,
            isVoiceSoon: false,
            palette: palette
        )
        XCTAssertEqual(
            KChannelRowAccessibility.stateParts(
                kind: .privateText,
                isUnread: true,
                mentionCount: 3,
                isMuted: true,
                isVoiceSoon: false,
                colors: mutedMentionColors
            ),
            [.kindKey("kit.channel.private"), .mentions(3), .unread, .muted]
        )
        XCTAssertFalse(
            KChannelRowAccessibility.showsTrailingPill(
                trailingBadgeText: "Soon",
                colors: mutedMentionColors
            )
        )

        // Muted unread channel with zero mentions suppresses the visual dot but still announces unread + muted.
        let mutedUnreadColors = KChannelRowColors.resolve(
            isUnread: true,
            mentionCount: 0,
            isSelected: false,
            isMuted: true,
            isVoiceSoon: false,
            palette: palette
        )
        XCTAssertFalse(mutedUnreadColors.showsUnreadDot)
        XCTAssertEqual(
            KChannelRowAccessibility.stateParts(
                kind: .text,
                isUnread: true,
                mentionCount: 0,
                isMuted: true,
                isVoiceSoon: false,
                colors: mutedUnreadColors
            ),
            [.unread, .muted]
        )

        // Single mention uses singular key; overflow uses 99+ key.
        let oneMentionColors = KChannelRowColors.resolve(
            isUnread: false,
            mentionCount: 1,
            isSelected: false,
            isMuted: false,
            isVoiceSoon: false,
            palette: palette
        )
        XCTAssertEqual(
            KChannelRowAccessibility.stateParts(
                kind: .text,
                isUnread: false,
                mentionCount: 1,
                isMuted: false,
                isVoiceSoon: false,
                colors: oneMentionColors
            ),
            [.mentionOne]
        )

        let overflowColors = KChannelRowColors.resolve(
            isUnread: true,
            mentionCount: 142,
            isSelected: false,
            isMuted: false,
            isVoiceSoon: false,
            palette: palette
        )
        XCTAssertEqual(
            KChannelRowAccessibility.stateParts(
                kind: .readOnly,
                isUnread: true,
                mentionCount: 142,
                isMuted: false,
                isVoiceSoon: false,
                colors: overflowColors
            ),
            [.kindKey("kit.channel.read_only"), .mentionsOverflow, .unread]
        )

        // Read-only unread channel announces both kind and unread.
        let readOnlyUnread = KChannelRowColors.resolve(
            isUnread: true,
            mentionCount: 0,
            isSelected: false,
            isMuted: false,
            isVoiceSoon: false,
            palette: palette
        )
        XCTAssertEqual(
            KChannelRowAccessibility.stateParts(
                kind: .readOnly,
                isUnread: true,
                mentionCount: 0,
                isMuted: false,
                isVoiceSoon: false,
                colors: readOnlyUnread
            ),
            [.kindKey("kit.channel.read_only"), .unread]
        )
        XCTAssertFalse(
            KChannelRowAccessibility.showsTrailingPill(
                trailingBadgeText: "Bientôt",
                colors: readOnlyUnread
            )
        )

        // Voice-soon shows trailing pill when non-blank and announces voice channel kind without unread.
        let voiceSoon = KChannelRowColors.resolve(
            isUnread: true,
            mentionCount: 0,
            isSelected: false,
            isMuted: false,
            isVoiceSoon: true,
            palette: palette
        )
        XCTAssertEqual(
            KChannelRowAccessibility.stateParts(
                kind: .voice,
                isUnread: true,
                mentionCount: 0,
                isMuted: false,
                isVoiceSoon: true,
                colors: voiceSoon
            ),
            [.kindKey("kit.channel.voice")]
        )
        XCTAssertTrue(
            KChannelRowAccessibility.showsTrailingPill(
                trailingBadgeText: "Bientôt",
                colors: voiceSoon
            )
        )
        XCTAssertFalse(
            KChannelRowAccessibility.showsTrailingPill(
                trailingBadgeText: "   ",
                colors: voiceSoon
            )
        )
    }

    func testSettingsRowColorsResolveAcrossRolesAndDisabledBadgeState() {
        let palette = KoderaTokens.dark

        let standard = KSettingsRowColors.resolve(
            role: .standard,
            accessory: .chevron,
            isEnabled: true,
            palette: palette
        )
        XCTAssertEqual(standard.title, palette.ink)
        XCTAssertEqual(standard.iconTileBackground, palette.muted)
        XCTAssertEqual(standard.accessory, palette.ink3)
        XCTAssertEqual(standard.badgeBackground, palette.action)
        XCTAssertEqual(standard.badgeForeground, palette.onInverse)

        let selected = KSettingsRowColors.resolve(
            role: .standard,
            accessory: .checkmark,
            isEnabled: true,
            palette: palette
        )
        XCTAssertEqual(selected.accessory, palette.action)

        let destructive = KSettingsRowColors.resolve(
            role: .destructive,
            accessory: .none,
            isEnabled: true,
            palette: palette
        )
        XCTAssertEqual(destructive.title, palette.badInk)
        XCTAssertEqual(destructive.iconTileBackground, palette.badSoft)
        XCTAssertEqual(destructive.iconForeground, palette.badInk)

        let disabled = KSettingsRowColors.resolve(
            role: .destructive,
            accessory: .badge(4),
            isEnabled: false,
            palette: palette
        )
        XCTAssertEqual(disabled.title, palette.onDisabled)
        XCTAssertEqual(disabled.iconTileBackground, palette.disabled)
        XCTAssertEqual(disabled.accessory, palette.onDisabled)
        XCTAssertEqual(disabled.badgeBackground, palette.disabled)
        XCTAssertEqual(disabled.badgeForeground, palette.onDisabled)
    }

    func testRowMetricTokensMatchMobileSpec() {
        let metrics = KoderaMetrics.standard
        XCTAssertEqual(metrics.sectionHeaderHeight, 32.0)
        XCTAssertEqual(metrics.channelRowHeight, 40.0)
        XCTAssertEqual(metrics.listRowHeight, 52.0)
        XCTAssertEqual(metrics.hitTargetMinimum, 44.0)
        XCTAssertEqual(metrics.hairline(displayScale: 3.0), 1.0 / 3.0, accuracy: 0.0001)
    }

    @MainActor
    func testChannelRowExpandsVerticallyAtAX3OnNarrowWidthWithoutTruncation() throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        defer {
            window.isHidden = true
            window.rootViewController = nil
            previous?.makeKeyAndVisible()
        }

        let longRow = KChannelRow(
            title: "coordination-communaute-internationale-et-evenements-locaux",
            subtitle: "Annonces hebdomadaires et organisation des rencontres de l'équipe",
            kind: .voice,
            isVoiceSoon: true,
            trailingBadgeText: "Bientôt disponible sur mobile",
            action: {}
        )
        .koderaTheme(KoderaTheme(theme: .dark))

        let standardHost = UIHostingController(
            rootView: longRow.environment(\.dynamicTypeSize, .large)
        )
        let ax3Host = UIHostingController(
            rootView: longRow.environment(\.dynamicTypeSize, .accessibility3)
        )

        let targetSize = CGSize(width: 320, height: UIView.layoutFittingExpandedSize.height)
        window.rootViewController = standardHost
        window.makeKeyAndVisible()
        let standardHeight = standardHost.sizeThatFits(in: targetSize).height

        window.rootViewController = ax3Host
        window.makeKeyAndVisible()
        let ax3Height = ax3Host.sizeThatFits(in: targetSize).height

        XCTAssertGreaterThanOrEqual(standardHeight, KoderaTokens.Mobile.HitTarget.minimum)
        XCTAssertGreaterThan(
            ax3Height,
            standardHeight * 2.0,
            "AX3 channel row should expand vertically to wrap long titles, subtitles, and pills without truncation"
        )
    }

    @MainActor
    func testSectionHeaderInteractiveToggleMeetsMinimumHitTargetHeight() throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        defer {
            window.isHidden = true
            window.rootViewController = nil
            previous?.makeKeyAndVisible()
        }

        let host = UIHostingController(
            rootView: KSectionHeader("Salons", isCollapsed: false, onToggle: {})
                .koderaTheme(KoderaTheme(theme: .dark))
        )
        window.rootViewController = host
        window.makeKeyAndVisible()

        let fitted = host.sizeThatFits(in: CGSize(width: 320, height: UIView.layoutFittingExpandedSize.height))
        XCTAssertGreaterThanOrEqual(fitted.height, KoderaTokens.Mobile.HitTarget.minimum)
    }

    @MainActor
    func testListAndSettingsPrimitivesRenderAcrossThemesAndAX3() throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        defer {
            window.isHidden = true
            window.rootViewController = nil
            previous?.makeKeyAndVisible()
        }

        for theme in [KoderaTokens.Theme.dark, .black, .light] {
            for dynamicType in [DynamicTypeSize.large, .accessibility3] {
                let host = UIHostingController(
                    rootView: ListPrimitivesShowcaseView()
                        .koderaTheme(KoderaTheme(theme: theme))
                        .environment(\.dynamicTypeSize, dynamicType)
                )
                window.rootViewController = host
                window.makeKeyAndVisible()
                host.view.layoutIfNeeded()
                XCTAssertGreaterThan(host.view.bounds.width, 0)
                XCTAssertGreaterThan(host.view.bounds.height, 0)
            }
        }
    }
}

@MainActor
private struct ListPrimitivesShowcaseView: View {
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                KSectionHeader(
                    "Salons généraux",
                    isCollapsed: false,
                    onToggle: {},
                    trailingIcon: .add,
                    trailingAccessibilityLabel: Text(verbatim: "Ajouter un salon"),
                    onTrailingAction: {}
                )
                KSectionHeader("Vocal", isCollapsed: true, onToggle: {})

                KChannelRow(title: "general", kind: .text, action: {})
                KChannelRow(title: "annonces", kind: .readOnly, isUnread: true, action: {})
                KChannelRow(title: "incidents", kind: .privateText, mentionCount: 12, isSelected: true, action: {})
                KChannelRow(title: "bruit", kind: .text, isUnread: true, isMuted: true, action: {})
                KChannelRow(
                    title: "Autour de moi",
                    subtitle: "3 personnes à proximité",
                    kind: .aroundMe,
                    action: {}
                )
                KChannelRow(
                    title: "Café quotidien",
                    kind: .voice,
                    isVoiceSoon: true,
                    trailingBadgeText: "Bientôt",
                    action: {}
                )

                KListGroup(header: "Apparence", footer: "Enregistrée sur cet appareil.") {
                    KSettingsRow(
                        title: "Sombre",
                        value: "Par défaut",
                        icon: .settings,
                        accessory: .checkmark,
                        action: {}
                    )
                    KListDivider(insetLeading: KoderaTokens.Space.s4 + KoderaTokens.Mobile.Icon.xl + KoderaTokens.Space.s3)
                    KSettingsRow(
                        title: "Noir OLED",
                        subtitle: "Fond noir pur",
                        icon: .info,
                        accessory: .chevron,
                        action: {}
                    )
                    KListDivider()
                    KSettingsRow(
                        title: "Notifications",
                        icon: .chat,
                        accessory: .badge(4),
                        action: {}
                    )
                    KListDivider()
                    KSettingsRow(
                        title: "Notifications désactivées",
                        icon: .chat,
                        accessory: .badge(2),
                        isEnabled: false,
                        action: {}
                    )
                    KListDivider()
                    KSettingsRow(
                        title: "Se déconnecter",
                        icon: .trash,
                        role: .destructive,
                        action: {}
                    )
                }
            }
            .padding(KoderaTokens.Space.s4)
        }
    }
}
