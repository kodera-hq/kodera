import SwiftUI
import UIKit
import KoderaClient

/// Presentation only. In particular, `.ready` is not a channel-access grant.
enum BlockingViewState: String, CaseIterable {
    case tile, loading, slow, unavailable, failed, ready
    case noWorkspace = "no-workspace"
    case notReady = "not-ready"

    static func presentation(member: OrganisationChannelsLoader.Member,
                             workspace: OrganisationChannelsLoader.Workspace,
                             elapsedTime: TimeInterval) -> Self {
        switch member {
        case .unavailable(.coreUnavailable): return .unavailable
        case .unavailable(.noOrganisationYet): return .noWorkspace
        case .loading: return loadingState(elapsedTime)
        case .loaded: break
        }
        switch workspace {
        case .hidden, .loading: return loadingState(elapsedTime)
        case .targetUnavailable: return .unavailable
        case .unavailable(.forbidden), .unavailable(.notFound): return .noWorkspace
        case .unavailable: return .unavailable
        case let .loaded(snapshot):
            if snapshot.setup.state == .failed { return .failed }
            if snapshot.state == .notInitialised || snapshot.setup.state != .ready { return .notReady }
            return .ready
        }
    }

    private static func loadingState(_ elapsed: TimeInterval) -> Self {
        elapsed < 0.4 ? .tile : elapsed < 5 ? .loading : .slow
    }

    var titleKey: String? {
        switch self {
        case .tile, .ready: nil
        case .loading, .slow: "shell.blocked.loading"
        case .unavailable: "shell.blocked.unavailable_title"
        case .noWorkspace: "shell.blocked.no_workspace_title"
        case .notReady: "shell.blocked.not_ready_title"
        case .failed: "shell.blocked.failed_title"
        }
    }
    var bodyKey: String? {
        switch self {
        case .tile, .loading, .ready: nil
        case .slow: "shell.blocked.slow"
        case .unavailable: "shell.blocked.unavailable_body"
        case .noWorkspace: "shell.blocked.no_workspace_body"
        case .notReady: "shell.blocked.not_ready_body"
        case .failed: "shell.blocked.failed_body"
        }
    }
    var actionKey: String? {
        switch self {
        case .tile, .loading, .ready: nil
        case .slow, .unavailable: "session.retry"
        case .noWorkspace, .notReady, .failed: "session.check_again"
        }
    }
    var signOutKey: String { "session.sign_out" }
    var isTerminal: Bool { [.unavailable, .noWorkspace, .notReady, .failed].contains(self) }
}

/// The monotonic clock is injectable, so the two boundaries need no real-time test waits.
struct BlockingLoadingTimer {
    private let now: () -> TimeInterval
    private let start: TimeInterval
    init(now: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }) {
        self.now = now
        self.start = now()
    }
    var elapsed: TimeInterval { max(0, now() - start) }
}

@MainActor
struct BlockingStateContainer: View {
    let member: OrganisationChannelsLoader.Member
    let workspace: OrganisationChannelsLoader.Workspace
    let onRetry: () -> Void
    let onSignOut: () -> Void
    @State private var elapsed: TimeInterval = 0

    private var isLoading: Bool {
        member == .loading || (memberIsLoaded && (workspace == .hidden || workspace == .loading))
    }
    private var memberIsLoaded: Bool { if case .loaded = member { true } else { false } }

    var body: some View {
        BlockingStateView(state: .presentation(member: member, workspace: workspace, elapsedTime: elapsed),
                          onRetry: onRetry, onSignOut: onSignOut)
            .task(id: isLoading) {
                elapsed = 0
                guard isLoading else { return }
                let timer = BlockingLoadingTimer()
                do {
                    try await Task.sleep(for: .milliseconds(400))
                    elapsed = max(0.4, timer.elapsed)
                    try await Task.sleep(for: .seconds(max(0, 5 - timer.elapsed)))
                    elapsed = max(5, timer.elapsed)
                } catch { return }
            }
    }
}

@MainActor
struct BlockingStateView: View {
    let state: BlockingViewState
    let onRetry: () -> Void
    let onSignOut: () -> Void
    /// Read-only layout evidence for the fixed footer, in viewport coordinates.
    var onSignOutLayout: ((CGRect) -> Void)? = nil
    @Environment(\.colorScheme) private var colorScheme
    @AccessibilityFocusState private var titleFocused: Bool

    var body: some View {
        let palette = KoderaTokens.activePalette(for: colorScheme)
        ScrollView {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s5) {
                KoderaMonogram()
                    .fill(palette.ink)
                    .padding(KoderaTokens.Space.s4)
                    .frame(width: (KoderaTokens.Space.s12 + KoderaTokens.Space.s4), height: (KoderaTokens.Space.s12 + KoderaTokens.Space.s4))
                    .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg))
                    .accessibilityHidden(true)
                if let title = state.titleKey {
                    Text(LocalizedStringKey(title))
                        .font(NativeTypography.title)
                        .accessibilityAddTraits(.isHeader)
                        .accessibilityFocused($titleFocused)
                }
                if state == .loading { ProgressView().accessibilityHidden(true) }
                if let body = state.bodyKey {
                    Text(LocalizedStringKey(body)).font(NativeTypography.body).foregroundStyle(palette.ink2)
                }
                if let action = state.actionKey {
                    Button(action: onRetry) {
                        Text(LocalizedStringKey(action))
                            .font(NativeTypography.emphasis)
                            .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
                    }
                    .buttonStyle(.bordered)
                    .foregroundStyle(palette.accentInk)
                }
            }
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: KoderaTokens.Space.shellDocumentMaxWidth, alignment: .leading)
            .padding(KoderaTokens.Space.s5)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            Button(role: .destructive, action: onSignOut) {
                Text(LocalizedStringKey(state.signOutKey))
                    .font(NativeTypography.emphasis)
                    .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.bordered)
            .foregroundStyle(palette.badInk)
            .accessibilityHint(Text("session.sign_out_hint"))
            .background {
                GeometryReader { geometry in
                    Color.clear.onAppear { onSignOutLayout?(geometry.frame(in: .named("blockingViewport"))) }
                }
            }
            .padding(KoderaTokens.Space.s5)
            .background(palette.page)
        }
        .foregroundStyle(palette.ink)
        .background(palette.page.ignoresSafeArea())
        .coordinateSpace(name: "blockingViewport")
        .task(id: state) {
            titleFocused = false
            guard let title = state.titleKey else { return }
            if state.isTerminal {
                // Moving focus reads the title. A second announcement would read it twice.
                await Task.yield()
                guard !Task.isCancelled else { return }
                titleFocused = true
            } else {
                // Loading speaks once per transition and never takes the member's focus.
                UIAccessibility.post(notification: .announcement, argument: NSLocalizedString(title, comment: ""))
            }
        }
    }
}
