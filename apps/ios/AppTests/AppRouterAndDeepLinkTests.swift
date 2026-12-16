import Foundation
import SwiftUI
import UIKit
import XCTest
import KoderaDomain
@testable import Kodera
@testable import KoderaAuth
@testable import KoderaClient

@MainActor
private final class PendingCommunityLookup {
    let entered = XCTestExpectation(description: "Community lookup is waiting")
    private var continuation: CheckedContinuation<AnonymousDiscoveryOutcome, Never>?

    func lookup() async -> AnonymousDiscoveryOutcome {
        await withCheckedContinuation {
            continuation = $0
            entered.fulfill()
        }
    }

    func answer(_ outcome: AnonymousDiscoveryOutcome) {
        let pending = continuation
        continuation = nil
        pending?.resume(returning: outcome)
    }
}

@MainActor
private struct DeferredJoinLinkProbe: View {
    let session: AppSessionModel
    let entry: OrganisationEntryModel
    @ObservedObject var router: AppRouter
    let observedLink: XCTestExpectation

    var body: some View {
        OrganisationEntryView(session: session, model: entry)
            .onChange(of: router.pendingDeepLink) { pending in
                if pending != nil { observedLink.fulfill() }
            }
    }
}

@MainActor
final class AppRouterAndDeepLinkTests: XCTestCase {
    private let hosts: Set<String> = ["app.kodera.test"]
    private let channelId = "33333333-3333-4333-8333-333333333333"
    private let secondOrg = "22222222-2222-4222-8222-222222222222"
    private var off: MatrixSessionExchangeWiring {
        MatrixSessionExchangeWiring(isEnabled: false, interactiveFallbackAvailable: false)
    }

    private func channelURL(slug: String = "atelier", id: String? = nil) throws -> URL {
        try XCTUnwrap(URL(string: "https://app.kodera.test/\(slug)/workspace/\(id ?? channelId)"))
    }

    private func currentChannel(_ session: AppSessionModel) throws -> (WorkspaceSnapshot, WorkspaceChannel) {
        guard case let .loaded(snapshot) = session.workspace else {
            XCTFail("Expected loaded workspace")
            throw CancellationError()
        }
        return (snapshot, try XCTUnwrap((snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels)).first))
    }

    private func channelNavigation(in controller: UIViewController) -> UINavigationController? {
        if let navigation = controller as? UINavigationController, navigation.viewControllers.count > 1 {
            return navigation
        }
        for child in controller.children {
            if let navigation = channelNavigation(in: child) { return navigation }
        }
        return nil
    }

    func testHostedChannelPushDeduplicatesAndNativePathPopClosesTheConversation() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off)
        let session = harness.model
        let router = session.router
        let (snapshot, channel) = try currentChannel(session)
        let baseline = session.activeSessionFenceRegistrations
        try await withPhase1HostedView(SignedInView(session: session).koderaTheme(KoderaTheme(theme: .dark))) { host in
            router.openChannel(channel, organisationId: snapshot.organisationId)
            let conversation = try XCTUnwrap(session.activeConversation)
            XCTAssertEqual(router.channelsPath, [.channel(ChannelRef(organisationId: snapshot.organisationId, channelId: channel.id))])
            router.openChannel(channel, organisationId: snapshot.organisationId)
            XCTAssertTrue(session.activeConversation === conversation)
            XCTAssertEqual(router.channelsPath.count, 1)
            XCTAssertEqual(session.activeSessionFenceRegistrations, baseline + 1)
            host.view.layoutIfNeeded()
            try await MatrixExchangeAppFixture.wait("native channel navigation becomes available") {
                guard let gesture = self.channelNavigation(in: host)?.interactivePopGestureRecognizer else { return false }
                return gesture.isEnabled && gesture.delegate?.gestureRecognizerShouldBegin?(gesture) == true
            }
            let navigation = try XCTUnwrap(self.channelNavigation(in: host))
            let gesture = try XCTUnwrap(navigation.interactivePopGestureRecognizer)
            XCTAssertEqual(gesture.delegate?.gestureRecognizerShouldBegin?(gesture), true)
            // NavigationStack writes this binding when the member swipes back.
            router.channelsPath.removeLast()
            XCTAssertNil(session.activeConversation)
            XCTAssertTrue(conversation.fence.isInvalidated)
            XCTAssertEqual(session.activeSessionFenceRegistrations, baseline)
            await conversation.waitUntilIdle()
            XCTAssertFalse(conversation.isSyncLoopRunning)
        }
    }

    func testDirectSessionOpenAndCloseKeepExistingCallersInSyncWithTheShell() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off)
        let (snapshot, channel) = try currentChannel(harness.model)
        harness.model.openChannel(channel, organisationId: snapshot.organisationId)
        XCTAssertEqual(harness.model.router.channelsPath.count, 1)
        harness.model.closeChannel()
        XCTAssertTrue(harness.model.router.channelsPath.isEmpty)
    }

    func testOpeningAnotherChannelReplacesTheRouteAndPopClosesTheConversation() async throws {
        let loader = OrganisationChannelsLoader()
        let harness = try await MatrixExchangeAppFixture.open(self, off, channels: loader)
        let (snapshot, first) = try currentChannel(harness.model)
        let second = WorkspaceChannel(id: "44444444-4444-4444-8444-444444444444", kind: .text,
            name: "Planning", templateKey: nil, topic: "", lifecycle: .active, roomState: .ready, isConfidential: false)
        var state = loader.state
        state.workspace = .loaded(WorkspaceSnapshot(organisationId: snapshot.organisationId, state: snapshot.state,
            setup: snapshot.setup, canInitialise: false, id: snapshot.id, categories: [], uncategorisedChannels: [first, second]))
        loader.onChange(state)
        let router = harness.model.router
        router.openChannel(first, organisationId: snapshot.organisationId)
        let original = try XCTUnwrap(harness.model.activeConversation)
        router.openChannel(second, organisationId: snapshot.organisationId)
        let replacement = try XCTUnwrap(harness.model.activeConversation)
        XCTAssertTrue(original.fence.isInvalidated)
        XCTAssertEqual(router.channelsPath, [.channel(ChannelRef(organisationId: snapshot.organisationId, channelId: second.id))])
        XCTAssertEqual(router.channelsPath.count, 1)
        XCTAssertEqual(harness.model.activeConversation?.scope.channelId, second.id)
        router.popChannel()
        XCTAssertTrue(replacement.fence.isInvalidated)
        XCTAssertTrue(router.channelsPath.isEmpty)
        XCTAssertNil(harness.model.activeConversation)
    }

    func testSignOutClearsBothPathsPendingLinkNoticeAndTabBeforeAnotherSignIn() async throws {
        let loader = OrganisationChannelsLoader()
        let harness = try await MatrixExchangeAppFixture.open(self, off, channels: loader)
        let router = harness.model.router
        let (snapshot, channel) = try currentChannel(harness.model)
        router.openChannel(channel, organisationId: snapshot.organisationId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)
        router.youPath = router.channelsPath
        router.tab = .you
        var loading = loader.state
        loading.workspace = .loading
        loader.onChange(loading)
        router.handleIncomingURL(try channelURL(), allowedHosts: hosts)
        XCTAssertNotNil(router.pendingDeepLink)
        router.deepLinkNoticeKey = "deeplink.other_workspace"
        harness.model.signOut()
        XCTAssertTrue(router.channelsPath.isEmpty)
        XCTAssertTrue(router.youPath.isEmpty)
        XCTAssertNil(router.pendingDeepLink)
        XCTAssertNil(router.deepLinkNoticeKey)
        XCTAssertEqual(router.tab, .channels)
        XCTAssertTrue(conversation.fence.isInvalidated)
        await harness.model.signOutTask?.value
        harness.model.signIn(issuer: MatrixExchangeAppFixture.issuer)
        await harness.model.signInTask?.value
        try await MatrixExchangeAppFixture.wait("replacement workspace loads") {
            if case .loaded = harness.model.workspace { true } else { false }
        }
        XCTAssertTrue(router.channelsPath.isEmpty)
        XCTAssertNil(harness.model.activeConversation)
    }

    func testOrganisationSwitchResetsTheShellWithoutAMountedView() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off,
            .init(secondOrganisationId: secondOrg, secondTenantSlug: "annexe"),
            organisationId: MatrixExchangeAppFixture.orgId)
        let (snapshot, channel) = try currentChannel(harness.model)
        let router = harness.model.router
        router.openChannel(channel, organisationId: snapshot.organisationId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)
        router.youPath = router.channelsPath
        router.deepLinkNoticeKey = "deeplink.other_workspace"
        router.tab = .you
        harness.model.selectOrganisation(id: secondOrg)
        try await MatrixExchangeAppFixture.wait("another organisation loads") {
            if case let .loaded(current) = harness.model.workspace { current.organisationId == self.secondOrg } else { false }
        }
        XCTAssertTrue(router.channelsPath.isEmpty)
        XCTAssertTrue(router.youPath.isEmpty)
        XCTAssertNil(router.deepLinkNoticeKey)
        XCTAssertEqual(router.tab, .channels)
        XCTAssertNil(harness.model.activeConversation)
        XCTAssertTrue(conversation.fence.isInvalidated)
    }

    func testAServiceSessionEndResetsRoutesAtTheFenceBoundary() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off)
        let (snapshot, channel) = try currentChannel(harness.model)
        let router = harness.model.router
        router.openChannel(channel, organisationId: snapshot.organisationId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)
        router.youPath = router.channelsPath
        router.deepLinkNoticeKey = "deeplink.other_workspace"
        try await harness.service.signOut()
        try await MatrixExchangeAppFixture.wait("session fence clears routes") { router.channelsPath.isEmpty }
        XCTAssertTrue(router.youPath.isEmpty)
        XCTAssertNil(router.deepLinkNoticeKey)
        XCTAssertNil(harness.model.activeConversation)
        XCTAssertTrue(conversation.fence.isInvalidated)
    }

    func testALinkReceivedDuringAnOrganisationSwitchUsesTheNewLoadedWorkspace() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off,
            .init(secondOrganisationId: secondOrg, secondTenantSlug: "annexe"),
            organisationId: MatrixExchangeAppFixture.orgId)
        harness.model.selectOrganisation(id: secondOrg)
        let router = harness.model.router
        router.handleIncomingURL(try channelURL(slug: "annexe", id: "34343434-3434-4343-8343-343434343434"), allowedHosts: hosts)
        XCTAssertNotNil(router.pendingDeepLink)
        try await MatrixExchangeAppFixture.wait("the selected workspace consumes the pending link") {
            harness.model.activeConversation?.scope.organisationId == self.secondOrg
        }
        XCTAssertNil(router.pendingDeepLink)
        XCTAssertNil(router.deepLinkNoticeKey)
        XCTAssertEqual(router.channelsPath.count, 1)
    }

    func testSignedOutPendingLinkSurvivesSignInAndIsConsumedWhenWorkspaceLoads() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off, launchOnly: true)
        XCTAssertEqual(harness.model.phase, .signedOut)
        let router = harness.model.router
        router.handleIncomingURL(try channelURL(), allowedHosts: hosts)
        XCTAssertNotNil(router.pendingDeepLink)
        XCTAssertTrue(router.channelsPath.isEmpty)
        harness.model.signIn(issuer: MatrixExchangeAppFixture.issuer)
        await harness.model.signInTask?.value
        try await MatrixExchangeAppFixture.wait("pending channel opens") { harness.model.activeConversation != nil }
        XCTAssertNil(router.pendingDeepLink)
        XCTAssertEqual(harness.model.activeConversation?.scope.channelId, channelId)
        XCTAssertEqual(router.channelsPath.count, 1)
    }

    func testOnlyNewerValidLinksReplaceTheSinglePendingSlot() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off, launchOnly: true)
        let router = harness.model.router
        router.handleIncomingURL(try channelURL(), allowedHosts: hosts)
        let original = router.pendingDeepLink
        for raw in ["http://app.kodera.test/join/atelier", "kodera://app.kodera.test/join/atelier",
                    "https://untrusted.test/join/atelier", "https://user@app.kodera.test/join/atelier",
                    "https://app.kodera.test/espace/callback/ios"] {
            router.handleIncomingURL(try XCTUnwrap(URL(string: raw)), allowedHosts: hosts)
            XCTAssertEqual(router.pendingDeepLink, original)
            XCTAssertNil(router.deepLinkNoticeKey)
        }
        router.handleIncomingURL(try XCTUnwrap(URL(string: "https://app.kodera.test/join/annexe")), allowedHosts: hosts)
        XCTAssertEqual(router.pendingDeepLink, .joinWorkspace(organisationSlug: "annexe"))
        XCTAssertTrue(router.channelsPath.isEmpty)
    }

    func testDifferentWorkspaceIsRefusedWithANoticeAndNoAuthorityChange() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off)
        let router = harness.model.router
        let phase = harness.model.phase
        let workspace = harness.model.workspace
        router.handleIncomingURL(try channelURL(slug: "annexe"), allowedHosts: hosts)
        XCTAssertNil(router.pendingDeepLink)
        XCTAssertEqual(router.deepLinkNoticeKey, "deeplink.other_workspace")
        XCTAssertNil(harness.model.activeConversation)
        XCTAssertTrue(router.channelsPath.isEmpty)
        XCTAssertEqual(harness.model.phase, phase)
        XCTAssertEqual(harness.model.workspace, workspace)
        router.dismissDeepLinkNotice()
        XCTAssertNil(router.deepLinkNoticeKey)
        router.handleIncomingURL(try channelURL(slug: "annexe"), allowedHosts: hosts)
        router.tab = .you
        XCTAssertNil(router.deepLinkNoticeKey)
        router.handleIncomingURL(try channelURL(slug: "annexe"), allowedHosts: hosts)
        let (snapshot, channel) = try currentChannel(harness.model)
        router.openChannel(channel, organisationId: snapshot.organisationId)
        XCTAssertNil(router.deepLinkNoticeKey)
        XCTAssertNotNil(harness.model.activeConversation)
    }

    func testUnsupportedAdmittedLinkShowsDismissibleNoticeWithoutReplacingPendingLink() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off, launchOnly: true)
        let router = harness.model.router
        router.handleIncomingURL(try channelURL(), allowedHosts: hosts)
        let pending = router.pendingDeepLink
        for path in [
            "/invitations/accept/abc",
            "/invitations/accept/22222222-2222-4222-8222-222222222222/atelier#secret-token",
            "/join#invite-code",
            "/spaces/foo",
        ] {
            router.handleIncomingURL(try XCTUnwrap(URL(string: "https://app.kodera.test" + path)), allowedHosts: hosts)
            XCTAssertEqual(router.deepLinkNoticeKey, "deeplink.unsupported")
            XCTAssertEqual(router.pendingDeepLink, pending)
            XCTAssertTrue(router.channelsPath.isEmpty)
            router.dismissDeepLinkNotice()
            XCTAssertNil(router.deepLinkNoticeKey)
        }
        // An unsupported link received before session entry survives reset(clearPending: false) across cold launch.
        router.handleIncomingURL(try XCTUnwrap(URL(string: "https://app.kodera.test/invitations/accept/22222222-2222-4222-8222-222222222222/atelier#tok")), allowedHosts: hosts)
        router.reset(clearPending: false)
        XCTAssertEqual(router.deepLinkNoticeKey, "deeplink.unsupported")
        XCTAssertEqual(router.pendingDeepLink, pending)
        // Full sign-out reset clears the notice.
        router.reset(clearPending: true)
        XCTAssertNil(router.deepLinkNoticeKey)
        router.handleIncomingURL(try XCTUnwrap(URL(string: "https://app.kodera.test/spaces/foo")), allowedHosts: hosts)
        router.handleIncomingURL(try XCTUnwrap(URL(string: "https://unknown.test/spaces/foo")), allowedHosts: hosts)
        XCTAssertEqual(router.deepLinkNoticeKey, "deeplink.unsupported")
        router.tab = .aroundMe
        XCTAssertNil(router.deepLinkNoticeKey)
    }

    func testLoadingAndNonReadyWorkspacesDeferLinksUntilReady() async throws {
        let loader = OrganisationChannelsLoader()
        let harness = try await MatrixExchangeAppFixture.open(self, off, channels: loader)
        let (snapshot, _) = try currentChannel(harness.model)
        let router = harness.model.router
        var state = loader.state
        state.workspace = .loading
        loader.onChange(state)
        router.handleIncomingURL(try channelURL(), allowedHosts: hosts)
        for setup in [WorkspaceSetupState.pending, .running, .failed] {
            state.workspace = .loaded(WorkspaceSnapshot(organisationId: snapshot.organisationId, state: snapshot.state,
                setup: WorkspaceSetup(state: setup, reason: nil), canInitialise: snapshot.canInitialise,
                id: snapshot.id, categories: snapshot.categories, uncategorisedChannels: snapshot.uncategorisedChannels))
            loader.onChange(state)
            XCTAssertNotNil(router.pendingDeepLink)
            XCTAssertTrue(router.channelsPath.isEmpty)
            XCTAssertNil(harness.model.activeConversation)
        }
        loader.onChange(loader.state)
        XCTAssertNil(router.pendingDeepLink)
        XCTAssertNotNil(harness.model.activeConversation)
    }

    func testMissingArchivedAndAudioChannelsNeverOpenFromLinks() async throws {
        let loader = OrganisationChannelsLoader()
        let harness = try await MatrixExchangeAppFixture.open(self, off, channels: loader)
        let (snapshot, original) = try currentChannel(harness.model)
        let router = harness.model.router
        router.handleIncomingURL(try channelURL(id: "44444444-4444-4444-8444-444444444444"), allowedHosts: hosts)
        XCTAssertNil(router.pendingDeepLink)
        XCTAssertNil(harness.model.activeConversation)
        for (kind, lifecycle) in [(WorkspaceChannelKind.audio, WorkspaceChannelLifecycle.active), (.text, .archived)] {
            let channel = WorkspaceChannel(id: original.id, kind: kind, name: original.name, templateKey: nil,
                topic: "", lifecycle: lifecycle, roomState: .ready, isConfidential: false)
            var state = loader.state
            state.workspace = .loaded(WorkspaceSnapshot(organisationId: snapshot.organisationId, state: snapshot.state,
                setup: snapshot.setup, canInitialise: false, id: snapshot.id, categories: [], uncategorisedChannels: [channel]))
            loader.onChange(state)
            router.handleIncomingURL(try channelURL(), allowedHosts: hosts)
            XCTAssertNil(router.pendingDeepLink)
            XCTAssertNil(harness.model.activeConversation)
            XCTAssertTrue(router.channelsPath.isEmpty)
            router.channelsPath = [.channel(ChannelRef(organisationId: snapshot.organisationId, channelId: channel.id))]
            XCTAssertTrue(router.channelsPath.isEmpty)
            XCTAssertNil(harness.model.activeConversation)
        }
    }

    func testSignedOutJoinLinkPrefillsOncePreservesEditsAndDoesNotLeakAcrossSignIn() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off, launchOnly: true)
        let suiteName = "JoinLinkTests." + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }
        let entry = OrganisationEntryModel(configuration: harness.model.configuration,
            recentWorkspacesStore: RecentWorkspacesStore(defaults: defaults))
        let router = harness.model.router
        let url = try XCTUnwrap(URL(string: "https://app.kodera.test/join/annexe"))
        router.handleIncomingURL(url, allowedHosts: hosts)
        func fields(in view: UIView) -> [UITextField] {
            (view as? UITextField).map { [$0] } ?? view.subviews.flatMap { fields(in: $0) }
        }
        try await withPhase1HostedView(OrganisationEntryView(session: harness.model, model: entry)) { host in
            try await MatrixExchangeAppFixture.wait("join link fills workspace search") {
                fields(in: host.view).contains { $0.text == "annexe" }
            }
            XCTAssertEqual(harness.model.phase, .signedOut)
            XCTAssertNil(router.pendingDeepLink)
            XCTAssertNil(router.consumePendingJoinSlug())
            XCTAssertTrue(router.channelsPath.isEmpty)
            let field = try XCTUnwrap(fields(in: host.view).first { $0.text == "annexe" })
            field.text = "edited-workspace"
            field.sendActions(for: .editingChanged)
            await Task.yield()
            host.beginAppearanceTransition(false, animated: false)
            host.endAppearanceTransition()
            host.beginAppearanceTransition(true, animated: false)
            host.endAppearanceTransition()
            host.view.layoutIfNeeded()
            XCTAssertEqual(field.text, "edited-workspace")
        }
        harness.model.signIn(issuer: MatrixExchangeAppFixture.issuer)
        await harness.model.signInTask?.value
        try await MatrixExchangeAppFixture.wait("a different workspace loads without a stale join notice") {
            if case .loaded = harness.model.workspace { true } else { false }
        }
        XCTAssertEqual(harness.model.loadedOrganisationSlug, "atelier")
        XCTAssertNil(router.pendingDeepLink)
        XCTAssertNil(router.deepLinkNoticeKey)
    }

    func testJoinUniversalLinkPushesWorkspaceScreenInLightDarkAndAX3() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off, launchOnly: true)
        let variants: [(KoderaTokens.Theme, ColorScheme, DynamicTypeSize)] = [
            (.light, .light, .large), (.dark, .dark, .large), (.dark, .dark, .accessibility3)
        ]
        for (theme, colorScheme, size) in variants {
            let suiteName = "JoinWorkspaceHostedTests." + UUID().uuidString
            let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
            defer { defaults.removePersistentDomain(forName: suiteName) }
            let store = RecentWorkspacesStore(defaults: defaults)
            store.record(slug: "atelier", displayName: "Atelier")
            let entry = OrganisationEntryModel(configuration: harness.model.configuration,
                recentWorkspacesStore: store)
            let root = OrganisationEntryView(session: harness.model, model: entry)
                .koderaTheme(KoderaTheme(theme: theme))
                .environment(\.colorScheme, colorScheme)
                .environment(\.dynamicTypeSize, size)
            try await withPhase1HostedView(root) { host in
                defer { host.view.endEditing(true) }
                harness.model.router.handleIncomingURL(
                    try XCTUnwrap(URL(string: "https://app.kodera.test/join/samourai")), allowedHosts: hosts)
                try await MatrixExchangeAppFixture.wait("the join link pushes the workspace screen") {
                    entry.isOtherWorkspaceExpanded && entry.organisationSlug == "samourai"
                        && self.channelNavigation(in: host)?.viewControllers.count == 2
                }
                let navigation = try XCTUnwrap(channelNavigation(in: host))
                func fields(in view: UIView) -> [UITextField] {
                    (view as? UITextField).map { [$0] } ?? view.subviews.flatMap { fields(in: $0) }
                }
                try await MatrixExchangeAppFixture.wait("the pushed field receives focus") {
                    fields(in: host.view).contains { $0.text == "samourai" && $0.isFirstResponder }
                }
                host.view.layoutIfNeeded()
                let field = try XCTUnwrap(fields(in: host.view).first { $0.text == "samourai" })
                XCTAssertEqual(fields(in: host.view).count, 1)
                XCTAssertFalse(navigation.navigationBar.isHidden)
                XCTAssertFalse(try XCTUnwrap(navigation.topViewController).navigationItem.hidesBackButton)
                XCTAssertGreaterThan(field.bounds.height, 0)
                XCTAssertGreaterThanOrEqual(field.convert(field.bounds, to: host.view).minY, host.view.safeAreaInsets.top)
                XCTAssertEqual(entry.presentation, .ready, "A join link only prefills; it grants no authority")
                XCTAssertNil(entry.selected)
                XCTAssertNil(entry.lookupTask)
                XCTAssertNil(harness.model.router.pendingDeepLink)
                XCTAssertEqual(harness.model.phase, .signedOut)
                XCTAssertEqual(entry.recentWorkspaces, [RecentWorkspace(slug: "atelier", displayName: "Atelier")])
            }
        }
    }

    func testHostedWorkspaceAttemptLocksNativePopUntilItEnds() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off, launchOnly: true)
        let suiteName = "WorkspacePopTests." + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }
        let entry = OrganisationEntryModel(configuration: harness.model.configuration,
            recentWorkspacesStore: RecentWorkspacesStore(defaults: defaults))
        let organisation = AnonymousOrganisationMetadata(
            organisationId: MatrixExchangeAppFixture.orgId, organisationSlug: "atelier",
            displayName: "Atelier", realm: "atelier", issuer: MatrixExchangeAppFixture.issuer,
            openidConfigurationURL: MatrixExchangeAppFixture.issuer + "/.well-known/openid-configuration")
        try await withPhase1HostedView(OrganisationEntryView(session: harness.model, model: entry)) { host in
            defer { host.view.endEditing(true); entry.endAttempt() }
            @MainActor func findNavigation(in controller: UIViewController) -> UINavigationController? {
                if let navigation = controller as? UINavigationController { return navigation }
                for child in controller.children {
                    if let navigation = findNavigation(in: child) { return navigation }
                }
                return nil
            }
            try await MatrixExchangeAppFixture.wait("the entry navigation has its UIKit delegate") {
                findNavigation(in: host)?.interactivePopGestureRecognizer?.delegate != nil
            }
            let navigation = try XCTUnwrap(findNavigation(in: host))
            let popGesture = try XCTUnwrap(navigation.interactivePopGestureRecognizer)
            let originalDelegate = try XCTUnwrap(popGesture.delegate)
            entry.otherWorkspaceExpandedInput = true
            try await MatrixExchangeAppFixture.wait("workspace edge gesture is ready") {
                navigation.viewControllers.count == 2 && navigation.transitionCoordinator == nil
                    && popGesture.isEnabled && popGesture.delegate?.gestureRecognizerShouldBegin?(popGesture) == true
            }
            XCTAssertTrue(popGesture.delegate === originalDelegate,
                          "Unlocked workspace navigation must keep UIKit's original delegate")
            let originalEnabled = popGesture.isEnabled
            entry.beginAttempt(.organisation(organisation))
            try await MatrixExchangeAppFixture.wait("workspace attempt locks the native pop gesture") {
                !popGesture.isEnabled && popGesture.delegate?.gestureRecognizerShouldBegin?(popGesture) == false
            }
            XCTAssertFalse(popGesture.isEnabled)
            XCTAssertFalse(popGesture.delegate === originalDelegate)
            XCTAssertEqual(popGesture.delegate?.gestureRecognizerShouldBegin?(popGesture), false)
            entry.otherWorkspaceExpandedInput = false
            XCTAssertTrue(entry.isOtherWorkspaceExpanded)
            XCTAssertEqual(navigation.viewControllers.count, 2)
            entry.endAttempt()
            try await MatrixExchangeAppFixture.wait("ending the attempt restores the original UIKit delegate") {
                popGesture.delegate === originalDelegate && popGesture.isEnabled == originalEnabled
            }
            XCTAssertTrue(popGesture.delegate === originalDelegate)
            XCTAssertEqual(popGesture.isEnabled, originalEnabled)
            XCTAssertEqual(popGesture.delegate?.gestureRecognizerShouldBegin?(popGesture), true)
            entry.otherWorkspaceExpandedInput = false
            try await MatrixExchangeAppFixture.wait("workspace can be closed after the attempt") {
                navigation.viewControllers.count == 1 && navigation.transitionCoordinator == nil
            }
            XCTAssertTrue(popGesture.delegate === originalDelegate)
            entry.otherWorkspaceExpandedInput = true
            try await MatrixExchangeAppFixture.wait("workspace can be pushed again") {
                navigation.viewControllers.count == 2 && navigation.transitionCoordinator == nil
                    && popGesture.delegate?.gestureRecognizerShouldBegin?(popGesture) == true
            }
            XCTAssertTrue(popGesture.delegate === originalDelegate)
            entry.otherWorkspaceExpandedInput = false
            try await MatrixExchangeAppFixture.wait("workspace can be popped again") {
                navigation.viewControllers.count == 1 && navigation.transitionCoordinator == nil
            }
            XCTAssertTrue(popGesture.delegate === originalDelegate,
                          "Repeated navigation must never clear or replace UIKit's delegate")
        }
    }

    func testJoinLinkWaitsForCommunityAttemptThenPrefillsWithoutAnotherLink() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off, launchOnly: true)
        let suiteName = "DeferredJoinTests." + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }
        let lookup = PendingCommunityLookup()
        let entry = OrganisationEntryModel(configuration: harness.model.configuration,
            communityLookup: { _ in await lookup.lookup() },
            recentWorkspacesStore: RecentWorkspacesStore(defaults: defaults))
        let router = harness.model.router
        let observedLink = expectation(description: "join link observed while Community is locked")
        let root = DeferredJoinLinkProbe(session: harness.model, entry: entry,
                                        router: router, observedLink: observedLink)
        try await withPhase1HostedView(root) { host in
            defer { lookup.answer(.cancelled); host.view.endEditing(true) }
            entry.slugInput = "original"
            try await MatrixExchangeAppFixture.wait("workspace discovery is active") { entry.canLookup }
            entry.beginAttempt(.community(.enter))
            entry.startCommunityAccess { _, _ in XCTFail("Failed discovery must not start sign-in") }
            let running = try XCTUnwrap(entry.quickEntryTask)
            await fulfillment(of: [lookup.entered], timeout: 5)
            router.handleIncomingURL(try XCTUnwrap(URL(string: "https://app.kodera.test/join/annexe")),
                                     allowedHosts: hosts)
            await fulfillment(of: [observedLink], timeout: 5)
            XCTAssertTrue(entry.isLocked)
            XCTAssertTrue(entry.quickEntryBusy)
            XCTAssertEqual(router.pendingDeepLink, .joinWorkspace(organisationSlug: "annexe"))
            XCTAssertFalse(entry.isOtherWorkspaceExpanded)
            XCTAssertEqual(entry.organisationSlug, "original")
            lookup.answer(.failure(.transport(.offline)))
            await running.value
            try await MatrixExchangeAppFixture.wait("the finished attempt consumes the deferred join link") {
                !entry.isLocked && entry.isOtherWorkspaceExpanded && entry.organisationSlug == "annexe"
                    && router.pendingDeepLink == nil && self.channelNavigation(in: host) != nil
            }
            XCTAssertNil(entry.lookupTask, "A join link only prefills the search")
            XCTAssertNil(entry.signInOrganisation)
            XCTAssertNil(router.consumePendingJoinSlug())
            XCTAssertEqual(harness.model.phase, .signedOut)
        }
    }

    func testConsumingJoinSlugLeavesChannelLinksPending() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off, launchOnly: true)
        let router = harness.model.router
        router.handleIncomingURL(try channelURL(), allowedHosts: hosts)
        let pending = router.pendingDeepLink
        XCTAssertNil(router.consumePendingJoinSlug())
        XCTAssertEqual(router.pendingDeepLink, pending)
    }

    func testJoinForCurrentWorkspaceSelectsChannelsWithoutOpeningAConversation() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, off)
        let router = harness.model.router
        router.tab = .you
        router.handleIncomingURL(try XCTUnwrap(URL(string: "https://app.kodera.test/join/atelier")), allowedHosts: hosts)
        XCTAssertNil(router.pendingDeepLink)
        XCTAssertEqual(router.tab, .channels)
        XCTAssertNil(harness.model.activeConversation)
    }

    func testConfiguredHostsMatchAssociatedDomainsAndNoticeIsLocalised() throws {
        let ios = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        let entitlements = try XCTUnwrap(PropertyListSerialization.propertyList(
            from: Data(contentsOf: ios.appendingPathComponent("App/Kodera.entitlements")), format: nil) as? [String: Any])
        let domains = try XCTUnwrap(entitlements["com.apple.developer.associated-domains"] as? [String])
        let hosts = Set(domains.filter { $0.hasPrefix("applinks:") }.map { String($0.dropFirst("applinks:".count)) })
        XCTAssertFalse(hosts.isEmpty)
        XCTAssertEqual(AppRouter.allowedHosts(), hosts)
        for language in ["en", "fr"] {
            let path = try XCTUnwrap(Bundle.main.path(forResource: language, ofType: "lproj"))
            let bundle = try XCTUnwrap(Bundle(path: path))
            for key in ["deeplink.other_workspace", "deeplink.unsupported", "kit.sheet.close",
                        "welcome.recent_workspaces", "welcome.recent_clear", "welcome.community_enter_hint"] {
                XCTAssertNotEqual(bundle.localizedString(forKey: key, value: nil, table: nil), key)
            }
        }
    }
}
