import Combine
import Foundation
import KoderaClient
import KoderaDomain

struct ChannelRef: Hashable, Codable, Sendable {
    let organisationId: String
    let channelId: String
}

enum AppTab: Hashable {
    case channels, aroundMe, you
}

enum AppRoute: Hashable {
    case channel(ChannelRef)
}

/// One shell for the selected workspace. Links describe destinations, never authority.
@MainActor
final class AppRouter: ObservableObject {
    @Published var tab: AppTab = .channels {
        didSet { if oldValue != tab { dismissDeepLinkNotice() } }
    }
    @Published var channelsPath: [AppRoute] = [] {
        didSet { if oldValue != channelsPath { reconcileChannel() } }
    }
    @Published var youPath: [AppRoute] = []
    @Published private(set) var pendingDeepLink: DeepLinkTarget?
    @Published var deepLinkNoticeKey: String?
    private weak var session: AppSessionModel?

    init(session: AppSessionModel) { self.session = session }

    static func allowedHosts(in bundle: Bundle = .main) -> Set<String> {
        Set((bundle.object(forInfoDictionaryKey: "KoderaUniversalLinkHosts") as? [String] ?? [])
            .map { $0.lowercased() }.filter(TrustPolicy.validDNSName))
    }

    func reset(clearPending: Bool = true) {
        channelsPath = []
        youPath = []
        tab = .channels
        if clearPending || deepLinkNoticeKey != "deeplink.unsupported" {
            deepLinkNoticeKey = nil
        }
        if clearPending { pendingDeepLink = nil }
    }

    func openChannel(_ channel: WorkspaceChannel, organisationId: String) {
        dismissDeepLinkNotice()
        guard let session else { return }
        let ref = ChannelRef(organisationId: organisationId, channelId: channel.id)
        let route = AppRoute.channel(ref)
        if channelsPath.last != route || session.activeConversation == nil {
            session.openChannel(channel, organisationId: organisationId)
            guard session.activeConversation?.scope.organisationId == ref.organisationId,
                  session.activeConversation?.scope.channelId == ref.channelId else { return }
            if channelsPath != [route] { channelsPath = [route] }
        }
        tab = .channels
    }

    func conversationOpened(_ ref: ChannelRef) {
        dismissDeepLinkNotice()
        let route = AppRoute.channel(ref)
        if channelsPath != [route] { channelsPath = [route] }
        tab = .channels
    }

    func popChannel() { if !channelsPath.isEmpty { channelsPath.removeLast() } }

    /// Session-driven closure (access loss included) must also remove the displayed route.
    func conversationClosed() { channelsPath = [] }

    private func reconcileChannel() {
        guard let session else { return }
        guard case let .channel(ref)? = channelsPath.last else {
            if session.activeConversation != nil { session.closeChannel() }
            return
        }
        guard case let .loaded(snapshot) = session.workspace, snapshot.organisationId == ref.organisationId,
              let channel = (snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels))
                .first(where: { $0.id == ref.channelId && $0.kind == .text && $0.lifecycle == .active }) else {
            channelsPath = []
            return
        }
        if session.activeConversation?.scope.organisationId == ref.organisationId,
           session.activeConversation?.scope.channelId == ref.channelId { return }
        session.openChannel(channel, organisationId: ref.organisationId)
        if session.activeConversation?.scope.organisationId != ref.organisationId ||
            session.activeConversation?.scope.channelId != ref.channelId { channelsPath = [] }
    }

    func handleIncomingURL(_ url: URL, allowedHosts: Set<String>? = nil) {
        switch KoderaDeepLinkParser.parse(url.absoluteString, allowedHosts: allowedHosts ?? Self.allowedHosts()) {
        case let .target(target):
            pendingDeepLink = target
            dismissDeepLinkNotice()
            consumePendingDeepLink()
        case .unsupported:
            deepLinkNoticeKey = "deeplink.unsupported"
        case nil:
            return
        }
    }

    func dismissDeepLinkNotice() { deepLinkNoticeKey = nil }

    func consumePendingJoinSlug() -> String? {
        guard case let .joinWorkspace(slug)? = pendingDeepLink else { return nil }
        pendingDeepLink = nil
        return slug
    }

    func consumePendingDeepLink() {
        guard let target = pendingDeepLink, let session, case .signedIn = session.phase,
              case .loaded = session.member, case let .loaded(snapshot) = session.workspace, snapshot.setup.state == .ready,
              let slug = session.loadedOrganisationSlug else { return }
        pendingDeepLink = nil
        guard target.organisationSlug.lowercased() == slug.lowercased() else {
            deepLinkNoticeKey = "deeplink.other_workspace"
            return
        }
        switch target {
        case .joinWorkspace:
            tab = .channels
        case let .channel(_, channelId, _):
            guard let channel = (snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels))
                .first(where: { $0.id == channelId && $0.kind == .text && $0.lifecycle == .active }) else { return }
            openChannel(channel, organisationId: snapshot.organisationId)
        }
    }
}
