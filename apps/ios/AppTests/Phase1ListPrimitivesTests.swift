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
        for theme in KoderaTokens.Theme.allCases {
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
            XCTAssertEqual(idle.badgeBackground, palette.muted)
            XCTAssertEqual(idle.titleStyle, .bodyCompact)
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
            XCTAssertEqual(unread.titleStyle, .author)
            XCTAssertEqual(unread.titleStyle.token.size, idle.titleStyle.token.size)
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
            XCTAssertEqual(selected.badgeBackground, palette.surface)
            XCTAssertEqual(selected.titleStyle, .author)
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
    func testChannelPillLeavesRoomForTitleAt320Points() throws {
        func render(pill: String) throws -> Phase1RenderedView {
            try Phase1RenderedView(
                KChannelRow(title: "Planning", isSelected: true, trailingBadgeText: pill, action: {})
                    .koderaTheme(KoderaTheme(theme: .dark))
                    .dynamicTypeSize(.xxxLarge)
                    .frame(width: 320)
            )
        }

        let short = try render(pill: "New")
        let long = try render(pill: String(repeating: "Available soon ", count: 10))
        try assertTrailingDetailCap(short: short, long: long, padding: KoderaTokens.Space.s3)
    }

    @MainActor
    func testSettingsValueLeavesRoomForTitleAndAccessoryAt320Points() throws {
        func render(value: String, at typeSize: DynamicTypeSize = .xxxLarge) throws -> Phase1RenderedView {
            try Phase1RenderedView(
                KSettingsRow(title: "Profile", value: value, icon: .person, accessory: .chevron)
                    .koderaTheme(KoderaTheme(theme: .dark))
                    .dynamicTypeSize(typeSize)
                    .frame(width: 320)
            )
        }

        let short = try render(value: "Auto")
        let longValue = String(repeating: "Automatically updated ", count: 10)
        let long = try render(value: longValue)
        let accessorySpace = KoderaMetrics.standard.iconSM + KoderaTokens.Space.s3
        try assertTrailingDetailCap(short: short, long: long, padding: KoderaTokens.Space.s4, accessorySpace: accessorySpace)
        let stacked = try render(value: longValue, at: .accessibility3)
        XCTAssertGreaterThan(stacked.height, long.height)
    }

    private func assertTrailingDetailCap(
        short: Phase1RenderedView,
        long: Phase1RenderedView,
        padding: CGFloat,
        accessorySpace: CGFloat = 0
    ) throws {
        XCTAssertEqual(long.width, 320)
        XCTAssertEqual(long.height, short.height, "Long inline detail must stay on one line")
        let changes = try XCTUnwrap(long.changedColumns(comparedWith: short))
        let contentWidth = CGFloat(long.width) - 2 * padding
        let detailEnd = CGFloat(long.width) - padding - accessorySpace
        XCTAssertGreaterThanOrEqual(CGFloat(changes.lowerBound), floor(detailEnd - contentWidth * 0.42))
        XCTAssertLessThan(CGFloat(changes.upperBound), detailEnd)
    }

    func testSectionChevronRotationTracksLayoutDirectionAndCollapseState() {
        XCTAssertEqual(KSectionHeader.chevronRotationDegrees(isCollapsed: true, layoutDirection: .leftToRight), -90)
        XCTAssertEqual(KSectionHeader.chevronRotationDegrees(isCollapsed: true, layoutDirection: .rightToLeft), 90)
        XCTAssertEqual(KSectionHeader.chevronRotationDegrees(isCollapsed: false, layoutDirection: .leftToRight), 0)
        XCTAssertEqual(KSectionHeader.chevronRotationDegrees(isCollapsed: false, layoutDirection: .rightToLeft), 0)
    }

    @MainActor
    func testStaticSettingsRowAndSectionHeaderPreserveAccessibilityState() async throws {
        let disabledState = KSettingsRow.staticAccessibilityState(accessory: .none, isEnabled: false)
        let enabledState = KSettingsRow.staticAccessibilityState(accessory: .none, isEnabled: true)
        let selectedDisabledState = KSettingsRow.staticAccessibilityState(accessory: .checkmark, isEnabled: false)
        XCTAssertEqual(disabledState, .init(isSelected: false, isNotEnabled: true))
        XCTAssertEqual(enabledState, .init(isSelected: false, isNotEnabled: false))
        XCTAssertEqual(selectedDisabledState, .init(isSelected: true, isNotEnabled: true))

        XCTAssertEqual(KSectionHeader.accessibilityStateKey(isCollapsed: true), "kit.section.collapsed")
        XCTAssertEqual(KSectionHeader.accessibilityStateKey(isCollapsed: false), "kit.section.expanded")
        XCTAssertNil(KSectionHeader.accessibilityStateKey(isCollapsed: nil))

        try await withPhase1HostedView(VStack {
            KSettingsRow(title: "Unavailable", isEnabled: false)
            KSettingsRow(title: "Available")
            KSectionHeader("Channels", isCollapsed: true)
            KSectionHeader("Settings", isCollapsed: false)
        }) { host in
            XCTAssertGreaterThan(host.view.bounds.width, 0)
            XCTAssertGreaterThan(host.view.bounds.height, 0)
        }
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
