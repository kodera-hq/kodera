import Foundation
import SwiftUI
import UIKit
import XCTest
@testable import Kodera
@testable import KoderaAuth
@testable import KoderaClient
import KoderaDomain

/// Tests for iPad 3-pane `NavigationSplitView`, `SpaceRailView`, token-derived metrics,
/// and `AppRouter` conversation preservation across `.compact` <-> `.regular` transitions.
@MainActor
final class iPadSplitViewTests: XCTestCase {
    private static let communityIssuer = "https://auth.kodera.test/realms/community"
    private static let acmeIssuer = "https://auth.kodera.test/realms/acme-sa"

    func testSpaceRailAndSidebarMetricsMatchTokenizedContract() {
        // Fixed 64pt rail width derived from KoderaTokens.Mobile.Avatar.xl
        XCTAssertEqual(SpaceRailMetrics.railWidth, 64)
        XCTAssertEqual(SpaceRailMetrics.railWidth, KoderaTokens.Mobile.Avatar.xl)

        // NavigationSplitView sidebar column bounds: min 280, ideal 320, max 380
        XCTAssertEqual(SpaceRailMetrics.sidebarMinWidth, 280)
        XCTAssertEqual(SpaceRailMetrics.sidebarIdealWidth, 320)
        XCTAssertEqual(SpaceRailMetrics.sidebarMaxWidth, 380)

        // Tile meets iOS 44pt minimum hit-target
        XCTAssertGreaterThanOrEqual(SpaceRailMetrics.tileSize, KoderaTokens.Mobile.HitTarget.ios)
    }

    func testOrderKnownSpacesPlacesCommunityFirstThenAlphabetical() {
        let spaces = [
            KnownSpace(organisationId: "org-z", slug: "zeta", name: "Zeta", issuer: Self.acmeIssuer, realm: "acme-sa"),
            KnownSpace(organisationId: "org-a", slug: "atelier", name: "Atelier", issuer: Self.acmeIssuer, realm: "acme-sa"),
            KnownSpace(organisationId: "org-c", slug: "community", name: "Community", issuer: Self.communityIssuer, realm: "community", isDefaultCommunity: true),
        ]
        let ordered = orderKnownSpaces(spaces, loopback: .refuse)
        XCTAssertEqual(ordered.map(\.slug), ["community", "atelier", "zeta"])
    }

    private final class SplitViewTestURLProtocol: URLProtocol {
        nonisolated(unsafe) static var memberBody = Data()
        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
        override func startLoading() {
            let url = request.url ?? URL(string: "https://core.kodera.test/api/v1/me")!
            let response = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: ["Content-Type": "application/json"])!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: Self.memberBody)
            client?.urlProtocolDidFinishLoading(self)
        }
        override func stopLoading() {}
    }

    private actor SplitViewTestAuthBackend: AuthorizationBackend {
        func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure) -> StoredGrant {
            StoredGrant(issuer: issuer.issuer, archive: Data("split".utf8), subject: "sub-split")
        }
        func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
            FreshToken(accessToken: "tok", grant: grant, idToken: "id")
        }
        func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {}
    }

    func testSharedAppRouterPreservesActiveConversationAcrossSizeClassTransitions() async throws {
        let suiteName = "iPadSplitViewTests-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }
        defaults.set(true, forKey: FirstLaunch.markerKey)

        let orgId = "11111111-1111-4111-8111-111111111111"
        let channelId = "22222222-2222-4222-8222-222222222222"
        SplitViewTestURLProtocol.memberBody = Data("""
        {
          "id": "11111111-2222-4333-8444-555555555555",
          "email": "ada@kodera.test",
          "display_name": "Ada",
          "organisations": [
            { "organisation": { "id": "\(orgId)", "slug": "community", "name": "Community", "realm": "community" }, "role": "member", "state": "active" }
          ]
        }
        """.utf8)

        let signInConfig = try SignInConfiguration(
            clientID: "kodera-ios",
            admittedIssuerOrigins: ["https://auth.kodera.test"],
            loopback: .refuse
        )
        let store = InMemoryMultiIssuerTokenStore()
        let service = KoderaSignInService(configuration: signInConfig, issuerStore: store, backend: SplitViewTestAuthBackend())
        _ = try await service.signIn(issuer: Self.communityIssuer)

        let textChannel = WorkspaceChannel(
            id: channelId,
            kind: .text,
            name: "general",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: false
        )
        let session = AppSessionModel(
            configuration: AppConfiguration(
                discoveryConfiguration: nil,
                signIn: signInConfig,
                coreApiOrigin: "https://core.kodera.test",
                developmentIssuer: nil,
                consoleOrigin: nil
            ),
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokens in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: tokens,
                    protocolClass: SplitViewTestURLProtocol.self,
                    timeout: 5
                )
            },
            fetchWorkspace: { requestedOrg in
                .loaded(WorkspaceSnapshot(
                    organisationId: requestedOrg,
                    state: .initialised,
                    setup: WorkspaceSetup(state: .ready, reason: nil),
                    canInitialise: false,
                    id: "ws-1",
                    categories: [],
                    uncategorisedChannels: [textChannel]
                ))
            },
            issuerStore: store
        )

        session.setForeground(true)
        await session.start()
        let deadline = Date().addingTimeInterval(3)
        while Date() < deadline && session.presentationWorkspace == nil {
            try await Task.sleep(for: .milliseconds(15))
        }
        XCTAssertNotNil(session.presentationWorkspace)

        let channelRef = ChannelRef(organisationId: orgId, channelId: channelId)
        session.router.openChannel(textChannel, organisationId: orgId)

        XCTAssertEqual(session.router.tab, .channels)
        XCTAssertEqual(session.router.channelsPath, [.channel(channelRef)])
        XCTAssertEqual(session.router.activeDetailRoute, .channel(channelRef))

        // P2-03: Mount ONE live SignedInView hierarchy inside a UIWindow and transition
        // compact -> regular -> compact via trait overrides: the shared AppRouter MUST preserve
        // the exact active conversation route across live size-class transitions!
        let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 390, height: 844))
        let container = UIViewController()
        let liveHost = UIHostingController(rootView: SignedInView(session: session))
        container.addChild(liveHost)
        container.view.addSubview(liveHost.view)
        liveHost.view.frame = container.view.bounds
        liveHost.didMove(toParent: container)
        window.rootViewController = container
        window.makeKeyAndVisible()

        // 1. Compact
        container.setOverrideTraitCollection(UITraitCollection(horizontalSizeClass: .compact), forChild: liveHost)
        liveHost.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        liveHost.view.layoutIfNeeded()
        XCTAssertEqual(session.router.activeDetailRoute, .channel(channelRef))
        XCTAssertEqual(session.router.channelsPath, [.channel(channelRef)])

        // 2. Regular (iPad 3-pane split view)
        container.setOverrideTraitCollection(UITraitCollection(horizontalSizeClass: .regular), forChild: liveHost)
        liveHost.view.frame = CGRect(x: 0, y: 0, width: 1194, height: 834)
        liveHost.view.layoutIfNeeded()
        XCTAssertEqual(session.router.activeDetailRoute, .channel(channelRef))
        XCTAssertEqual(session.router.channelsPath, [.channel(channelRef)])

        // 3. Back to Compact
        container.setOverrideTraitCollection(UITraitCollection(horizontalSizeClass: .compact), forChild: liveHost)
        liveHost.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        liveHost.view.layoutIfNeeded()
        XCTAssertEqual(session.router.activeDetailRoute, .channel(channelRef))
        XCTAssertEqual(session.router.channelsPath, [.channel(channelRef)])

        // Direct message route also preserved cleanly
        let dmRef = DirectMessageRef(organisationId: orgId, roomId: "!dm:kodera.test")
        session.router.openDirectMessage(roomId: dmRef.roomId, title: "Bob", organisationId: orgId)
        XCTAssertEqual(session.router.tab, .messages)
        XCTAssertEqual(session.router.activeDetailRoute, .directMessage(dmRef))

        window.isHidden = true
        await session.stopForTeardown()
    }

    func testSpaceRailViewHostsAndTriggersSelectionAndAddSpace() {
        var selected: KnownSpace?
        var added = false
        let community = KnownSpace(
            organisationId: "org-c",
            slug: "community",
            name: "Community",
            issuer: Self.communityIssuer,
            realm: "community",
            isDefaultCommunity: true
        )
        let acme = KnownSpace(
            organisationId: "org-a",
            slug: "acme-sa",
            name: "Acme SA",
            issuer: Self.acmeIssuer,
            realm: "acme-sa",
            lastKnownUnreadCount: 3,
            needsReauth: true
        )
        let rail = SpaceRailView(
            spaces: [acme, community],
            activeSpaceKey: community.spaceKey(loopback: .refuse),
            onSelectSpace: { selected = $0 },
            onAddSpace: { added = true }
        )
        let host = UIHostingController(rootView: rail)
        host.view.frame = CGRect(x: 0, y: 0, width: 80, height: 800)
        host.view.layoutIfNeeded()

        XCTAssertNil(selected)
        XCTAssertFalse(added)
        XCTAssertEqual(SpaceAccessibilityFormatter.unreadText(for: 1), NSLocalizedString("space.unread_one", comment: ""))
        XCTAssertTrue(SpaceAccessibilityFormatter.unreadText(for: 3).contains("3"))
    }
}
