import Combine
import Foundation
import KoderaClient
import KoderaDomain

struct ChannelRef: Hashable, Codable, Sendable {
    let organisationId: String
    let channelId: String
}

struct DirectMessageRef: Hashable, Codable, Sendable {
    let organisationId: String
    let roomId: String
}

enum AppTab: Hashable {
    case channels, messages, aroundMe, you
}

enum AppRoute: Hashable {
    case channel(ChannelRef)
    case directMessage(DirectMessageRef)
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
    @Published var messagesPath: [AppRoute] = [] {
        didSet { if oldValue != messagesPath { reconcileDirectMessage() } }
    }
    @Published var youPath: [AppRoute] = []
    @Published private(set) var pendingDeepLink: DeepLinkTarget?
    @Published var deepLinkNoticeKey: String?
    private weak var session: AppSessionModel?

    init(session: AppSessionModel) { self.session = session }

    /// The active conversation route shared across compact `NavigationStack` and regular
    /// `NavigationSplitView` layouts so size-class/rotation changes never drop the open conversation.
    var activeDetailRoute: AppRoute? {
        switch tab {
        case .channels:
            return channelsPath.last ?? messagesPath.last
        case .messages:
            return messagesPath.last ?? channelsPath.last
        case .aroundMe, .you:
            return nil
        }
    }

    static func allowedHosts(in bundle: Bundle = .main) -> Set<String> {
        Set((bundle.object(forInfoDictionaryKey: "KoderaUniversalLinkHosts") as? [String] ?? [])
            .map { $0.lowercased() }.filter(TrustPolicy.validDNSName))
    }

    func reset(clearPending: Bool = true) {
        channelsPath = []
        messagesPath = []
        youPath = []
        tab = .channels
        if clearPending || deepLinkNoticeKey != "deeplink.unsupported" {
            deepLinkNoticeKey = nil
        }
        if clearPending { pendingDeepLink = nil }
    }

    func openChannel(_ channel: WorkspaceChannel, organisationId: String, highlightEventId: String? = nil) {
        dismissDeepLinkNotice()
        guard let session else { return }
        let ref = ChannelRef(organisationId: organisationId, channelId: channel.id)
        let route = AppRoute.channel(ref)
        if !messagesPath.isEmpty { messagesPath = [] }
        if channelsPath.last != route || session.activeChannelScope == nil || highlightEventId != nil {
            session.openChannel(channel, organisationId: organisationId, highlightEventId: highlightEventId)
            guard session.activeChannelScope?.organisationId == ref.organisationId,
                  session.activeChannelScope?.channelId == ref.channelId else { return }
            if channelsPath != [route] { channelsPath = [route] }
        }
        tab = .channels
    }

    func openDirectMessage(roomId: String, title: String, organisationId: String, highlightEventId: String? = nil) {
        dismissDeepLinkNotice()
        guard let session else { return }
        let ref = DirectMessageRef(organisationId: organisationId, roomId: roomId)
        let route = AppRoute.directMessage(ref)
        if !channelsPath.isEmpty { channelsPath = [] }
        if messagesPath.last != route || session.activeChannelScope?.directRoomId != roomId || highlightEventId != nil {
            session.openDirectMessage(roomId: roomId, title: title, organisationId: organisationId, highlightEventId: highlightEventId)
            guard session.activeChannelScope?.organisationId == ref.organisationId,
                  session.activeChannelScope?.directRoomId == ref.roomId else { return }
            if messagesPath != [route] { messagesPath = [route] }
        }
        tab = .messages
    }

    func conversationOpened(_ ref: ChannelRef) {
        dismissDeepLinkNotice()
        let route = AppRoute.channel(ref)
        if !messagesPath.isEmpty { messagesPath = [] }
        if channelsPath != [route] { channelsPath = [route] }
        tab = .channels
    }

    func directMessageOpened(_ ref: DirectMessageRef) {
        dismissDeepLinkNotice()
        let route = AppRoute.directMessage(ref)
        if !channelsPath.isEmpty { channelsPath = [] }
        if messagesPath != [route] { messagesPath = [route] }
        tab = .messages
    }

    func popChannel() { if !channelsPath.isEmpty { channelsPath.removeLast() } }

    func popDirectMessage() { if !messagesPath.isEmpty { messagesPath.removeLast() } }

    /// Session-driven closure (access loss included) must also remove the displayed route.
    func conversationClosed() {
        channelsPath = []
        messagesPath = []
    }

    private func reconcileChannel() {
        guard let session else { return }
        guard case let .channel(ref)? = channelsPath.last else {
            if let scope = session.activeChannelScope, !scope.isDirectMessage { session.closeChannel() }
            return
        }
        guard case let .loaded(snapshot) = session.workspace, snapshot.organisationId == ref.organisationId,
              let channel = (snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels))
                .first(where: { $0.id == ref.channelId && $0.kind == .text && $0.lifecycle == .active }) else {
            channelsPath = []
            return
        }
        if session.activeChannelScope?.organisationId == ref.organisationId,
           session.activeChannelScope?.channelId == ref.channelId { return }
        session.openChannel(channel, organisationId: ref.organisationId)
        if session.activeChannelScope?.organisationId != ref.organisationId ||
            session.activeChannelScope?.channelId != ref.channelId { channelsPath = [] }
    }

    private func reconcileDirectMessage() {
        guard let session else { return }
        guard case let .directMessage(ref)? = messagesPath.last else {
            if let scope = session.activeChannelScope, scope.isDirectMessage { session.closeChannel() }
            return
        }
        guard case let .loaded(snapshot) = session.workspace, snapshot.organisationId == ref.organisationId else {
            messagesPath = []
            return
        }
        if session.activeChannelScope?.organisationId == ref.organisationId,
           session.activeChannelScope?.directRoomId == ref.roomId { return }
        let title = session.directMessagesController.summaries.first(where: { $0.roomId == ref.roomId })?.name ?? ref.roomId
        session.openDirectMessage(roomId: ref.roomId, title: title, organisationId: ref.organisationId)
        if session.activeChannelScope?.directRoomId != ref.roomId { messagesPath = [] }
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
        guard let target = pendingDeepLink, let session, case .signedIn = session.phase else { return }
        // Incoming invite links MUST present whenever signed in — including no-organisation / non-ready state!
        switch target {
        case let .workspaceInvite(code):
            pendingDeepLink = nil
            session.receiveIncomingInvite(.workspace(code: code))
            return
        case let .organisationInvite(organisationId, organisationSlug, token):
            pendingDeepLink = nil
            session.receiveIncomingInvite(.organisation(
                organisationId: organisationId,
                organisationSlug: organisationSlug,
                token: token
            ))
            return
        case .channel, .joinWorkspace:
            break
        }
        guard case .loaded = session.member, case let .loaded(snapshot) = session.workspace, snapshot.setup.state == .ready,
              let slug = session.loadedOrganisationSlug else { return }
        pendingDeepLink = nil
        guard let targetSlug = target.organisationSlug, targetSlug.lowercased() == slug.lowercased() else {
            deepLinkNoticeKey = "deeplink.other_workspace"
            return
        }
        switch target {
        case .joinWorkspace:
            tab = .channels
        case let .channel(_, channelId, eventId):
            guard let channel = (snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels))
                .first(where: { $0.id == channelId && $0.kind == .text && $0.lifecycle == .active }) else { return }
            openChannel(channel, organisationId: snapshot.organisationId, highlightEventId: eventId)
        case .workspaceInvite, .organisationInvite:
            break
        }
    }
}
