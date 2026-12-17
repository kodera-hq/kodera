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

    func testChannelRowsRouteVoiceToTheSheetAndTextToTheWorkspace() throws {
        let voice = listChannel("Café vocal", kind: .audio, roomState: .pending)
        let text = listChannel("Bienvenue")
        var voiceSheetNames: [String] = []
        var openedChannels: [WorkspaceChannel] = []
        var openedOrganisation: String?
        let screen = makeChannelList(channels: [voice, text]) { channel, organisationId in
            openedChannels.append(channel)
            openedOrganisation = organisationId
        }
        let organisationId = try XCTUnwrap(screen.snapshot?.organisationId)
        let selectVoice: (WorkspaceChannel) -> Void = { voiceSheetNames.append($0.name) }

        try XCTUnwrap(screen.channelAction(for: voice, organisationId: organisationId, onSelectVoice: selectVoice))()
        XCTAssertEqual(voiceSheetNames, [voice.name])
        XCTAssertTrue(openedChannels.isEmpty)

        try XCTUnwrap(screen.channelAction(for: text, organisationId: organisationId, onSelectVoice: selectVoice))()
        XCTAssertEqual(voiceSheetNames, [voice.name])
        XCTAssertEqual(openedChannels, [text])
        XCTAssertEqual(openedOrganisation, organisationId)

        for kind in [WorkspaceChannelKind.audio, .text] {
            let archived = listChannel("Archives", kind: kind, lifecycle: .archived)
            XCTAssertNil(screen.channelAction(for: archived, organisationId: organisationId, onSelectVoice: selectVoice))
        }
        for unavailableScreen in [
            makeChannelList(channels: [text], isRefreshing: true),
            makeChannelList(channels: [text], isWorkspaceLoaded: false),
            makeChannelList(channels: [text], failureKey: "workspace.connection_unavailable"),
        ] {
            XCTAssertNil(unavailableScreen.channelAction(for: text, organisationId: organisationId, onSelectVoice: selectVoice))
        }
    }

    func testTextChannelActionsRequireReadyWorkspaceSetup() throws {
        let channel = listChannel("General")
        var openedChannels: [WorkspaceChannel] = []

        for state in [WorkspaceSetupState.pending, .running, .failed, .ready] {
            let screen = makeChannelList(channels: [channel], setupState: state) { channel, _ in
                openedChannels.append(channel)
            }
            let organisationId = try XCTUnwrap(screen.snapshot?.organisationId)
            let action = screen.channelAction(for: channel, organisationId: organisationId) { _ in
                XCTFail("A text channel should open in the workspace")
            }
            if state == .ready {
                try XCTUnwrap(action)()
            } else {
                XCTAssertNil(action, "Workspace setup is \(state)")
            }
        }

        XCTAssertEqual(openedChannels, [channel])
    }

    func testArchivedChannelRowsAreDimmedWithoutAnnouncingMuted() throws {
        let text = listChannel("Text archive", lifecycle: .archived)
        let voice = listChannel("Voice archive", kind: .audio, lifecycle: .archived)
        let screen = makeChannelList(channels: [text, voice])
        let organisationId = try XCTUnwrap(screen.snapshot?.organisationId)
        let palette = KoderaTokens.Theme.light.palette

        for channel in [text, voice] {
            let row = screen.channelRow(channel, organisationId: organisationId)
            let colors = row.resolvedColors(in: palette)
            XCTAssertNil(row.action)
            XCTAssertEqual(colors.title, palette.ink3)
            XCTAssertEqual(colors.icon, palette.ink4)
            let expectedParts: [KChannelAccessibilityPart] = channel.kind == .audio
                ? [.kindKey("kit.channel.voice")]
                : []
            XCTAssertEqual(row.accessibilityParts(colors: colors), expectedParts)
        }
    }

    func testChannelListShowsAndAnnouncesWorkspaceNotices() async throws {
        let channels = [listChannel("General")]
        let notices = [
            (makeChannelList(channels: channels, workspaceSignOutNotice: "session.workspace_sign_out_retry"),
             "session.workspace_sign_out_retry"),
            (makeChannelList(channels: channels, workspaceSignOutNotice: "session.workspace_sign_out_shared"),
             "session.workspace_sign_out_shared"),
            (makeChannelList(channels: channels, setupState: .failed), "workspace.setup_failed"),
        ]

        for (screen, key) in notices {
            let announcement = expectation(description: "Visible workspace notice announces \(key)")
            let fixture = screen
                .frame(width: 390, height: 714)
                .environment(\.postAccessibilityAnnouncement, { argument in
                    XCTAssertEqual((argument as? NSAttributedString)?.string, NSLocalizedString(key, comment: ""))
                    announcement.fulfill()
                })

            try await withPhase1HostedView(fixture) { _ in
                let result = await XCTWaiter.fulfillment(of: [announcement], timeout: 2)
                XCTAssertEqual(result, .completed)
            }
        }
    }

    func testTwelveChannelRowsFitOnAn844PointPhoneWithSearchCollapsed() async throws {
        let channels = (1...12).map { listChannel("Channel \($0)") }
        let screen = makeChannelList(channels: channels)
        let screenHeight: CGFloat = 844
        let statusBarHeight: CGFloat = 47
        let tabBarAndBottomInset: CGFloat = 83
        let contentHeight = try await scrollHeight(
            of: screen,
            viewportHeight: screenHeight - statusBarHeight - tabBarAndBottomInset,
            typeSize: .large,
            width: 390,
            fitsViewport: true
        )
        XCTAssertGreaterThanOrEqual(contentHeight, 12 * KoderaTokens.Mobile.HitTarget.minimum)
    }

    func testChannelListReflowsAtAX3And320Points() async throws {
        let channels = [
            listChannel("Bienvenue aux nouvelles équipes de conception"),
            listChannel("Rendez-vous des équipes de conception et d’accompagnement", kind: .audio),
            listChannel("Échanges des membres du quartier des Érables", lifecycle: .archived),
        ]
        let screen = makeChannelList(channels: channels)
        let standard = try await scrollHeight(of: screen, viewportHeight: 420, typeSize: .large)
        let expanded = try await scrollHeight(of: screen, viewportHeight: 420, typeSize: .accessibility3)
        XCTAssertGreaterThan(expanded, standard)
    }

    func testWorkspaceMenuSheetReflowsAtAX3And320Points() async throws {
        let sheet = WorkspaceMenuSheet(
            workspaceName: "Communauté du quartier des Érables et des jardins partagés",
            channelCount: 12,
            canRetryChannels: true,
            isWorkspaceLoaded: true,
            onRefresh: {},
            onOpenProximity: {},
            onSignOutWorkspace: {}
        )
        let standard = try await scrollHeight(of: sheet, viewportHeight: 380, typeSize: .large)
        let expanded = try await scrollHeight(of: sheet, viewportHeight: 380, typeSize: .accessibility3)
        XCTAssertGreaterThan(expanded, standard)
    }

    func testWorkspaceMenuSheetSummarisesChannelCounts() {
        let summaries: [(Int?, String?)] = [
            (nil, nil),
            (0, NSLocalizedString("workspace.channel_count_zero", comment: "")),
            (1, NSLocalizedString("workspace.channel_count_one", comment: "")),
            (12, String.localizedStringWithFormat(NSLocalizedString("workspace.channel_count_many", comment: ""), 12)),
        ]

        for (count, summary) in summaries {
            let sheet = WorkspaceMenuSheet(
                workspaceName: "Design Studio",
                channelCount: count,
                canRetryChannels: true,
                isWorkspaceLoaded: true,
                onRefresh: {},
                onOpenProximity: {},
                onSignOutWorkspace: {}
            )
            XCTAssertEqual(sheet.channelSummary, summary)
        }
    }

    func testVoiceCallSheetReflowsAtAX3And320Points() async throws {
        let session = VoiceCallSession(
            engine: ProfileLayoutTestVoiceEngine(),
            systemBridge: NoOpVoiceCallSystemBridge(),
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                throw .unavailable
            }
        )
        let sheet = VoiceCallSheet(
            callSession: session,
            channelName: "Rendez-vous des équipes de conception et d’accompagnement des nouveaux membres"
        )
        let standard = try await scrollHeight(of: sheet, viewportHeight: 380, typeSize: .large)
        let expanded = try await scrollHeight(of: sheet, viewportHeight: 380, typeSize: .accessibility3)
        XCTAssertGreaterThan(expanded, standard)
    }

    func testPresentedVoiceCallSheetTracksThemePreferenceInHostedWindow() async throws {
        let preferences: [(ThemePreference, UIUserInterfaceStyle)] = [
            (.dark, .dark), (.light, .light), (.system, .unspecified), (.black, .dark), (.system, .unspecified),
        ]
        for systemStyle in [UIUserInterfaceStyle.light, .dark] {
            let (defaults, suite) = try isolatedDefaults()
            defer { defaults.removePersistentDomain(forName: suite) }
            let view = VoiceCallSheetPresenter().defaultAppStorage(defaults)

            try await withPhase1HostedView(view) { host in
                let window = try XCTUnwrap(host.view.window)
                window.overrideUserInterfaceStyle = systemStyle
                var originalSheet: UIViewController?

                for (preference, overrideStyle) in preferences {
                    defaults.set(preference.rawValue, forKey: ThemePreference.storageKey)
                    let expectedStyle = overrideStyle == .unspecified ? systemStyle : overrideStyle
                    let deadline = ContinuousClock.now + .seconds(2)
                    while ContinuousClock.now < deadline {
                        if let sheet = host.presentedViewController,
                           sheet.overrideUserInterfaceStyle == overrideStyle,
                           sheet.traitCollection.userInterfaceStyle == expectedStyle {
                            break
                        }
                        try await Task.sleep(for: .milliseconds(20))
                    }

                    let sheet = try XCTUnwrap(host.presentedViewController)
                    let context = "\(preference) preference with window style \(systemStyle.rawValue)"
                    XCTAssertEqual(sheet.overrideUserInterfaceStyle, overrideStyle, context)
                    XCTAssertEqual(sheet.traitCollection.userInterfaceStyle, expectedStyle, context)
                    XCTAssertEqual(host.traitCollection.userInterfaceStyle, systemStyle, context)
                    if let originalSheet {
                        XCTAssertTrue(sheet === originalSheet, context)
                    } else {
                        originalSheet = sheet
                    }
                }
            }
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

    private func makeChannelList(
        channels: [WorkspaceChannel],
        isWorkspaceLoaded: Bool = true,
        isRefreshing: Bool = false,
        failureKey: String? = nil,
        workspaceSignOutNotice: String? = nil,
        setupState: WorkspaceSetupState = .ready,
        onOpenChannel: @escaping (WorkspaceChannel, String) -> Void = { _, _ in }
    ) -> ChannelListScreen {
        let radioDriver = ChannelListTestRadioDriver()
        return ChannelListScreen(
            organisationName: "Communauté du quartier des Érables",
            snapshot: WorkspaceSnapshot(
                organisationId: UUID().uuidString,
                state: .initialised,
                setup: WorkspaceSetup(state: setupState, reason: nil),
                canInitialise: false,
                id: nil,
                categories: [],
                uncategorisedChannels: channels
            ),
            isWorkspaceLoaded: isWorkspaceLoaded,
            isRefreshing: isRefreshing,
            failureKey: failureKey,
            workspaceSignOutNotice: workspaceSignOutNotice,
            canRetryChannels: !isRefreshing,
            proximityRadioSession: VoluntaryProximityRadioSession(gattDriver: radioDriver, bonjourDriver: radioDriver),
            onRefresh: {},
            onOpenProximity: {},
            onSignOutWorkspace: {},
            onOpenChannel: onOpenChannel
        )
    }

    private func listChannel(
        _ name: String,
        kind: WorkspaceChannelKind = .text,
        lifecycle: WorkspaceChannelLifecycle = .active,
        roomState: WorkspaceChannelRoomState = .ready
    ) -> WorkspaceChannel {
        WorkspaceChannel(
            id: UUID().uuidString, kind: kind, name: name, templateKey: nil,
            topic: "", lifecycle: lifecycle, roomState: roomState, isConfidential: false
        )
    }

    private func scrollHeight(
        of screen: some View,
        viewportHeight: CGFloat,
        typeSize: DynamicTypeSize,
        width: CGFloat = 320,
        fitsViewport: Bool = false
    ) async throws -> CGFloat {
        let content = screen
            .environment(\.dynamicTypeSize, typeSize)
            .frame(width: width, height: viewportHeight)
        var height: CGFloat = 0
        try await withPhase1HostedView(content) { host in
            host.view.layoutIfNeeded()
            let scroll = try XCTUnwrap(firstScrollView(in: host.view))
            XCTAssertEqual(scroll.bounds.width, width, accuracy: 1)
            XCTAssertLessThanOrEqual(scroll.contentSize.width, scroll.bounds.width + 1)
            XCTAssertGreaterThan(scroll.contentSize.height, 0)
            height = scroll.contentSize.height
            if fitsViewport {
                let insets = scroll.adjustedContentInset
                XCTAssertLessThanOrEqual(height + insets.top + insets.bottom, scroll.bounds.height + 1)
            }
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

@MainActor
private final class ChannelListTestRadioDriver: ProximityGattRadioDriver, ProximityBonjourLanDriver {
    var onPeerTokenObserved: (@MainActor (Data, Int) -> Void)?
    var onPeerTxtObserved: (@MainActor ([String: String]) -> Void)?
    var onFailure: (@MainActor (ProximityRadioAdapterError) -> Void)?

    func startAdvertisingAndScanning(ephemeralToken: Data) throws {}
    func startAdvertisingAndBrowsing(txtRecord: [String: String], quicPort: UInt16) throws {}
    func stopAll() {}
}

private struct AppearanceSelectionProbe: View {
    @AppStorage(ThemePreference.storageKey) private var selection: ThemePreference = .defaultPreference
    let onAppearSelection: (Binding<ThemePreference>) -> Void

    var body: some View {
        Color.clear.onAppear { onAppearSelection($selection) }
    }
}

@MainActor
private final class ProfileLayoutTestVoiceEngine: VoiceMediaEngine {
    var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?
    func connect(url: URL, token: String, listenOnly: Bool, startMuted: Bool, startHeld: Bool) async throws -> UUID { UUID() }
    func setMicrophoneEnabled(_ enabled: Bool) async throws {}
    func setAudioPaused(_ paused: Bool) async throws {}
    func disconnect(handle: UUID?) async {}
}

private struct VoiceCallSheetPresenter: View {
    @State private var showsSheet = false
    @StateObject private var callSession = VoiceCallSession(
        engine: ProfileLayoutTestVoiceEngine(),
        systemBridge: NoOpVoiceCallSystemBridge(),
        grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
            throw .unavailable
        }
    )

    var body: some View {
        Color.clear
            .sheet(isPresented: $showsSheet) {
                VoiceCallSheet(callSession: callSession, channelName: "General")
                    .kSheetChrome()
            }
            .onAppear { showsSheet = true }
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

    func testFilterMatchesChannelAndCategoryNamesWithoutCaseOrAccents() {
        let snapshot = workspace(
            categories: [("design", "Équipe Design", ["maquettes", "revue"]), ("ops", "Ops", ["cafétéria", "planning"])],
            uncategorised: ["point café", "accueil"]
        )
        let channelMatches = ChannelListFilter(snapshot: snapshot, query: "  CAFE ")
        XCTAssertTrue(channelMatches.isSearching)
        XCTAssertEqual(channelMatches.sections.map(\.id), ["uncategorised", "category:ops"])
        XCTAssertEqual(channelMatches.sections.flatMap(\.channels).map(\.name), ["point café", "cafétéria"])
        XCTAssertFalse(channelMatches.showsNoMatches)

        let categoryMatches = ChannelListFilter(snapshot: snapshot, query: "equipe DESIGN")
        XCTAssertEqual(categoryMatches.sections.map(\.id), ["category:design"])
        XCTAssertEqual(categoryMatches.sections.flatMap(\.channels).map(\.name), ["maquettes", "revue"])
    }

    func testEmptyQueryKeepsEntryOrderAndUnmatchedQueryShowsEmptyState() {
        let snapshot = workspace(
            categories: [("design", "Design", ["maquettes"]), ("empty", "Empty", [])],
            uncategorised: ["accueil"]
        )
        for query in ["", " \n  "] {
            let filter = ChannelListFilter(snapshot: snapshot, query: query)
            XCTAssertFalse(filter.isSearching)
            XCTAssertFalse(filter.showsNoMatches)
            XCTAssertEqual(filter.sections.map(\.id), ["uncategorised", "category:design", "category:empty"])
            XCTAssertEqual(filter.sections.flatMap(\.channels).map(\.name), ["accueil", "maquettes"])
        }

        let filter = ChannelListFilter(snapshot: snapshot, query: "calendar")
        XCTAssertTrue(filter.showsNoMatches)
        XCTAssertTrue(filter.sections.isEmpty)
    }

    func testCollapsedSectionsPersistPerOrganisation() throws {
        let suite = "ChannelListEntryTests.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let otherOrganisationId = "22222222-2222-4222-8222-222222222222"
        let section = "category:design"
        let store = ChannelSectionCollapseStore(defaults: defaults)
        XCTAssertTrue(store.collapsedSections(for: organisationId).isEmpty)
        XCTAssertEqual(store.toggle(section, for: organisationId), [section])
        XCTAssertTrue(store.collapsedSections(for: otherOrganisationId).isEmpty)
        XCTAssertEqual(store.toggle("uncategorised", for: otherOrganisationId), ["uncategorised"])

        let reopenedStore = ChannelSectionCollapseStore(defaults: try XCTUnwrap(UserDefaults(suiteName: suite)))
        XCTAssertEqual(reopenedStore.collapsedSections(for: organisationId), [section])
        XCTAssertEqual(reopenedStore.collapsedSections(for: otherOrganisationId), ["uncategorised"])
        XCTAssertTrue(reopenedStore.toggle(section, for: organisationId).isEmpty)
        XCTAssertEqual(store.collapsedSections(for: otherOrganisationId), ["uncategorised"])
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
