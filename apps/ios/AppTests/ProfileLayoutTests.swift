import Foundation
import SwiftUI
import UIKit
import XCTest
@testable import Kodera
@testable import KoderaClient

@MainActor
final class ProfileLayoutTests: XCTestCase {
    func testReleaseSectionsIncludePreferencesAndExcludeDeveloperControls() {
        XCTAssertEqual(ProfileLayout.sections(isDebug: false), [.title, .member, .preferences, .signOut])
        XCTAssertFalse(ProfileLayout.sections(isDebug: false).contains(.diagnostics))
    }

    func testDebugSectionsAddTheDiagnosticsRowBelowSignOut() {
        XCTAssertEqual(ProfileLayout.sections(isDebug: true), [.title, .member, .preferences, .signOut, .diagnostics])
    }

#if DEBUG
    func testThisDebugBuildShowsTheDiagnosticsRow() {
        XCTAssertEqual(ProfileLayout.current, ProfileLayout.sections(isDebug: true))
    }

    func testDiagnosticsShowsTheSixCardsInOrder() {
        XCTAssertEqual(DeveloperDiagnosticsView.cards, [
            .voiceCallDock,
            .passkeyDeviceBinding,
            .docsWorkspace,
            .soundPreferences,
            .channelPoll,
            .workspacePreferences,
        ])
    }
#else
    func testThisReleaseBuildExcludesDeveloperControls() {
        XCTAssertEqual(ProfileLayout.current, ProfileLayout.sections(isDebug: false))
    }
#endif

    func testAppearanceOptionLabelsResolveInEnglishAndFrench() throws {
        let english = try localisedBundle("en")
        let french = try localisedBundle("fr")
        let labels: [(ThemePreference, String, String)] = [
            (.dark, "Dark", "Sombre"),
            (.black, "Black", "Noir OLED"),
            (.light, "Light", "Clair"),
            (.system, "System", "Système"),
        ]
        XCTAssertEqual(ThemePreference.allCases, labels.map { $0.0 })
        for (option, en, fr) in labels {
            let key = option.displayLabelKey
            XCTAssertEqual(english.localizedString(forKey: key, value: nil, table: nil), en)
            XCTAssertEqual(french.localizedString(forKey: key, value: nil, table: nil), fr)
            let row = AppearanceScreen.optionRow(for: option, selection: .constant(option))
            XCTAssertEqual(row.subtitle != nil, option == .black || option == .system)
        }
    }

    func testAppearanceRowsPersistEveryOptionAndResolveItsTheme() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let expectedThemes: [(ThemePreference, KoderaTokens.Theme, KoderaTokens.Theme)] = [
            (.black, .black, .black),
            (.light, .light, .light),
            (.system, .light, .dark),
            (.dark, .dark, .dark),
        ]
        XCTAssertNil(defaults.string(forKey: ThemePreference.storageKey))
        var previous = ThemePreference.defaultPreference
        for (option, lightTheme, darkTheme) in expectedThemes {
            var selection: Binding<ThemePreference>?
            let probe = AppearanceSelectionProbe { selection = $0 }.defaultAppStorage(defaults)
            try await withPhase1HostedView(probe) { _ in
                let selection = try XCTUnwrap(selection)
                XCTAssertEqual(selection.wrappedValue, previous)
                let row = AppearanceScreen.optionRow(for: option, selection: selection)
                XCTAssertEqual(row.accessory, .none)
                try XCTUnwrap(row.action)()
                let stored = ThemePreference(storedValue: defaults.string(forKey: ThemePreference.storageKey))
                XCTAssertEqual(defaults.string(forKey: ThemePreference.storageKey), option.rawValue)
                XCTAssertEqual(stored.resolveTheme(systemColorScheme: .light), lightTheme)
                XCTAssertEqual(stored.resolveTheme(systemColorScheme: .dark), darkTheme)
                let checked = ThemePreference.allCases.filter {
                    AppearanceScreen.optionRow(for: $0, selection: .constant(stored)).accessory == .checkmark
                }
                XCTAssertEqual(checked, [option])
            }
            previous = option
        }
    }

    func testAppearanceSheetReflowsAt320PointsAcrossPreferences() async throws {
        let (defaults, suite) = try isolatedDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        for option in ThemePreference.allCases {
            defaults.set(option.rawValue, forKey: ThemePreference.storageKey)
            let sheet = AppearanceScreen().defaultAppStorage(defaults)
            let standardHeight = try await scrollHeight(of: sheet, viewportHeight: 380, typeSize: .large)
            let accessibilityHeight = try await scrollHeight(of: sheet, viewportHeight: 380, typeSize: .accessibility3)
            XCTAssertGreaterThan(accessibilityHeight, standardHeight, option.rawValue)
            XCTAssertGreaterThan(accessibilityHeight, 380, option.rawValue)
        }
    }

    func testYouScreenReflowsAllMemberStatesAt320Points() async throws {
        let states: [OrganisationChannelsLoader.Member] = [
            .loading,
            .loaded(name: "Éléonore de La Fontaine", organisation: "Communauté du quartier des Érables"),
            .loaded(name: "Éléonore de La Fontaine", organisation: nil),
            .unavailable(.coreUnavailable),
            .unavailable(.noOrganisationYet),
        ]
        var expandedHeights: [CGFloat] = []
        for member in states {
            let screen = makeYouScreen(member: member, hasWorkspace: false)
            let standardHeight = try await scrollHeight(of: screen, viewportHeight: 480, typeSize: .large)
            let expandedHeight = try await scrollHeight(of: screen, viewportHeight: 480, typeSize: .accessibility3)
            XCTAssertGreaterThan(expandedHeight, standardHeight, "\(member)")
            expandedHeights.append(expandedHeight)
        }
        XCTAssertGreaterThan(expandedHeights[1], expandedHeights[2], "The workspace label must add room in the member card")
        XCTAssertGreaterThan(expandedHeights[3], expandedHeights[0], "Retry and its warning must have room")
        XCTAssertGreaterThan(expandedHeights[4], expandedHeights[0], "Check again and its message must have room")
    }

    func testYouScreenAccountActionsAndNoticeStayReachable() async throws {
        var workspaceSignOuts = 0
        var allSignOuts = 0
        let member = OrganisationChannelsLoader.Member.loaded(name: "Alex Morgan", organisation: "Design Studio")
        let screen = makeYouScreen(member: member, hasWorkspace: true, onSignOutWorkspace: {
            workspaceSignOuts += 1
        }, onSignOut: {
            allSignOuts += 1
        })
        let workspaceRow = try XCTUnwrap(screen.workspaceSignOutRow)
        XCTAssertEqual(workspaceRow.role, .destructive)
        XCTAssertEqual(screen.signOutRow.role, .destructive)
        try XCTUnwrap(workspaceRow.action)()
        XCTAssertEqual(workspaceSignOuts, 1)
        XCTAssertEqual(allSignOuts, 0)
        try XCTUnwrap(screen.signOutRow.action)()
        XCTAssertEqual(allSignOuts, 1)
        XCTAssertEqual(workspaceSignOuts, 1)
        XCTAssertNil(makeYouScreen(member: member, hasWorkspace: false).workspaceSignOutRow)

        let standardHeight = try await scrollHeight(of: screen, viewportHeight: 480, typeSize: .large)
        XCTAssertLessThanOrEqual(standardHeight, 480, "Both sign-out rows must fit in the initial viewport")
        let expandedHeight = try await scrollHeight(of: screen, viewportHeight: 480, typeSize: .accessibility3)

        for notice in ["session.workspace_sign_out_retry", "session.workspace_sign_out_shared"] {
            let screenWithNotice = makeYouScreen(member: member, hasWorkspace: true, notice: notice)
            let noticeHeight = try await scrollHeight(of: screenWithNotice, viewportHeight: 480, typeSize: .accessibility3)
            XCTAssertGreaterThan(noticeHeight, expandedHeight, "The workspace sign-out notice must have room to wrap")
        }
    }

    @MainActor
    func testLiveThemeTransitionsRevertToSystemAppearanceInHostedWindow() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first(where: \.isKeyWindow)

        for simulatedSystem in [UIUserInterfaceStyle.light, UIUserInterfaceStyle.dark] {
            let (defaults, suite) = try isolatedDefaults()
            defer { defaults.removePersistentDomain(forName: suite) }

            let window = UIWindow(windowScene: scene)
            window.overrideUserInterfaceStyle = simulatedSystem
            let host = UIHostingController(rootView: AppearanceScreen().defaultAppStorage(defaults))
            defer {
                window.isHidden = true
                window.rootViewController = nil
                previous?.makeKeyAndVisible()
            }

            window.rootViewController = host
            window.makeKeyAndVisible()
            host.view.layoutIfNeeded()
            try await Task.sleep(for: .milliseconds(100))

            // Default preference is dark even on a light simulated system window.
            XCTAssertEqual(host.overrideUserInterfaceStyle, .dark)
            XCTAssertEqual(host.traitCollection.userInterfaceStyle, .dark)

            defaults.set(ThemePreference.light.rawValue, forKey: ThemePreference.storageKey)
            try await Task.sleep(for: .milliseconds(100))
            XCTAssertEqual(host.overrideUserInterfaceStyle, .light)
            XCTAssertEqual(host.traitCollection.userInterfaceStyle, .light)

            defaults.set(ThemePreference.system.rawValue, forKey: ThemePreference.storageKey)
            try await Task.sleep(for: .milliseconds(100))
            XCTAssertEqual(host.overrideUserInterfaceStyle, .unspecified)
            XCTAssertEqual(host.traitCollection.userInterfaceStyle, simulatedSystem)

            defaults.set(ThemePreference.black.rawValue, forKey: ThemePreference.storageKey)
            try await Task.sleep(for: .milliseconds(100))
            XCTAssertEqual(host.overrideUserInterfaceStyle, .dark)
            XCTAssertEqual(host.traitCollection.userInterfaceStyle, .dark)

            defaults.set(ThemePreference.system.rawValue, forKey: ThemePreference.storageKey)
            try await Task.sleep(for: .milliseconds(100))
            XCTAssertEqual(host.overrideUserInterfaceStyle, .unspecified)
            XCTAssertEqual(host.traitCollection.userInterfaceStyle, simulatedSystem)
        }
    }

    func testDiagnosticsCopyResolvesInFrenchAndEnglish() throws {
        let expected: [String: (fr: String, en: String)] = [
            "diagnostics.open": ("Diagnostics développeur", "Developer diagnostics"),
            "diagnostics.title": ("Diagnostics développeur", "Developer diagnostics"),
            "diagnostics.notice": ("Visible uniquement dans les versions de développement.", "Only shown in development builds."),
            "diagnostics.back": ("Retour", "Back"),
        ]
        let french = try localisedBundle("fr")
        let english = try localisedBundle("en")
        for (key, value) in expected {
            XCTAssertEqual(french.localizedString(forKey: key, value: nil, table: nil), value.fr, key)
            XCTAssertEqual(english.localizedString(forKey: key, value: nil, table: nil), value.en, key)
        }
    }

    private func localisedBundle(_ language: String) throws -> Bundle {
        let path = try XCTUnwrap(Bundle.main.path(forResource: language, ofType: "lproj"), "no \(language).lproj")
        return try XCTUnwrap(Bundle(path: path))
    }

    private func isolatedDefaults() throws -> (UserDefaults, String) {
        let suite = "ProfileLayoutTests.\(UUID().uuidString)"
        return (try XCTUnwrap(UserDefaults(suiteName: suite)), suite)
    }

    private func makeYouScreen(
        member: OrganisationChannelsLoader.Member,
        hasWorkspace: Bool,
        notice: String? = nil,
        onSignOutWorkspace: @escaping () -> Void = {},
        onSignOut: @escaping () -> Void = {}
    ) -> YouScreen {
        YouScreen(
            member: member,
            hasLoadedWorkspace: hasWorkspace,
            workspaceSignOutNotice: notice,
            onReloadMember: {},
            onCheckMemberAgain: {},
            onSignOutWorkspace: onSignOutWorkspace,
            onSignOut: onSignOut
        )
    }

    private func scrollHeight(of screen: some View, viewportHeight: CGFloat, typeSize: DynamicTypeSize) async throws -> CGFloat {
        let content = screen
            .environment(\.dynamicTypeSize, typeSize)
            .frame(width: 320, height: viewportHeight)
        var height: CGFloat = 0
        try await withPhase1HostedView(content) { host in
            host.view.layoutIfNeeded()
            let scroll = try XCTUnwrap(firstScrollView(in: host.view))
            XCTAssertEqual(scroll.bounds.width, 320, accuracy: 1)
            XCTAssertLessThanOrEqual(scroll.contentSize.width, scroll.bounds.width + 1)
            XCTAssertGreaterThan(scroll.contentSize.height, 0)
            height = scroll.contentSize.height
            if height > scroll.bounds.height {
                let end = height - scroll.bounds.height + scroll.adjustedContentInset.bottom
                scroll.setContentOffset(CGPoint(x: 0, y: end), animated: false)
                XCTAssertEqual(scroll.contentOffset.y, end, accuracy: 1)
            }
        }
        return height
    }

    private func firstScrollView(in view: UIView) -> UIScrollView? {
        if let scroll = view as? UIScrollView { return scroll }
        return view.subviews.lazy.compactMap { self.firstScrollView(in: $0) }.first
    }
}

private struct AppearanceSelectionProbe: View {
    @AppStorage(ThemePreference.storageKey) private var selection: ThemePreference = .defaultPreference
    let onAppearSelection: (Binding<ThemePreference>) -> Void

    var body: some View {
        Color.clear.onAppear { onAppearSelection($selection) }
    }
}

/// The channel list shows what the server returned and derives nothing from a name.
final class ChannelListEntryTests: XCTestCase {
    private let organisationId = "11111111-1111-4111-8111-111111111111"

    func testNamesThatUsedToMatchTheCommunityStructureAddNoSubtitleBadgeOrInvite() {
        let snapshot = workspace(
            categories: [
                ("33333333-3333-4333-8333-333333333331", "Core Kodera", ["strategy", "dev"]),
                ("33333333-3333-4333-8333-333333333332", "Design Partners", ["partner-onboarding"]),
            ],
            uncategorised: ["ops-oncall"]
        )
        let entries = ChannelListEntry.entries(for: snapshot)

        XCTAssertEqual(entries.map(describe), [
            "uncategorised",
            "#ops-oncall",
            "header:Core Kodera",
            "#strategy",
            "#dev",
            "header:Design Partners",
            "#partner-onboarding",
        ])
    }

    func testTheListHasTheSameShapeWhateverTheNames() {
        let telling = workspace(
            categories: [("33333333-3333-4333-8333-333333333331", "Core Kodera", ["strategy", "kodera-git-tracker"])],
            uncategorised: []
        )
        let neutral = workspace(
            categories: [("33333333-3333-4333-8333-333333333331", "Alpha", ["beta", "gamma"])],
            uncategorised: []
        )

        XCTAssertEqual(
            ChannelListEntry.entries(for: telling).map(shape),
            ChannelListEntry.entries(for: neutral).map(shape)
        )
        XCTAssertEqual(ChannelListEntry.entries(for: telling).first, .categoryHeader(
            id: "33333333-3333-4333-8333-333333333331",
            title: "Core Kodera"
        ))
    }

    func testEntryIdentitiesAreUniqueAcrossHeadersAndChannels() {
        let snapshot = workspace(
            categories: [("same", "Same", ["same"])],
            uncategorised: ["other"]
        )
        let ids = ChannelListEntry.entries(for: snapshot).map(\.id)
        XCTAssertEqual(Set(ids).count, ids.count)
    }

    private func workspace(categories: [(id: String, name: String, channels: [String])], uncategorised: [String]) -> WorkspaceSnapshot {
        WorkspaceSnapshot(
            organisationId: organisationId,
            state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false,
            id: nil,
            categories: categories.map { category in
                WorkspaceCategory(
                    id: category.id,
                    name: category.name,
                    templateKey: nil,
                    channels: category.channels.map(channel)
                )
            },
            uncategorisedChannels: uncategorised.map(channel)
        )
    }

    private func channel(_ name: String) -> WorkspaceChannel {
        WorkspaceChannel(id: "channel-" + name, kind: .text, name: name, templateKey: nil, topic: "",
                         lifecycle: .active, roomState: .ready, isConfidential: false)
    }

    private func describe(_ entry: ChannelListEntry) -> String {
        switch entry {
        case .uncategorisedHeader: "uncategorised"
        case let .categoryHeader(_, title): "header:" + title
        case let .channel(channel): "#" + channel.name
        }
    }

    private func shape(_ entry: ChannelListEntry) -> String {
        switch entry {
        case .uncategorisedHeader: "uncategorised"
        case .categoryHeader: "header"
        case .channel: "channel"
        }
    }
}
