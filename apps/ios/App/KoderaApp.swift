import BackgroundTasks
import KoderaClient
import KoderaNotificationSession
import Network
import SwiftUI
import UIKit
import UserNotifications

enum RootAppearance {
    static let colorScheme: ColorScheme = .dark
}

@MainActor
final class KoderaAppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    private weak var session: AppSessionModel?
    private var bufferedApnsHexToken: String?
    private var bufferedTapTarget: PushTapTarget?

    func attach(session: AppSessionModel) {
        self.session = session
        if let token = bufferedApnsHexToken {
            bufferedApnsHexToken = nil
            session.handleApnsDeviceToken(token)
        }
        if let tap = bufferedTapTarget {
            bufferedTapTarget = nil
            session.handleValidatedPushTap(tap)
        }
    }

    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        return true
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        let hex = ApnsPushSubscriptionPayload.hexToken(from: deviceToken)
        if let session {
            session.handleApnsDeviceToken(hex)
        } else {
            bufferedApnsHexToken = hex
        }
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        // Silent fail-closed: push remains inactive without logging PII or token state.
    }

    func application(
        _ application: UIApplication,
        didReceiveRemoteNotification userInfo: [AnyHashable: Any],
        fetchCompletionHandler completionHandler: @escaping (UIBackgroundFetchResult) -> Void
    ) {
        guard let payload = Dec3ApnsPayloadParser.parse(userInfo: userInfo),
              payload.isBackgroundWakeup,
              let session else {
            completionHandler(.noData)
            return
        }
        Task { @MainActor in
            let fetched = await session.handleSilentPushBackgroundWakeup()
            completionHandler(fetched ? .newData : .noData)
        }
    }

    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification
    ) async -> UNNotificationPresentationOptions {
        guard let target = PushTapTarget.parse(userInfo: notification.request.content.userInfo) else {
            return [.banner, .sound, .badge]
        }
        return await MainActor.run {
            guard let session, session.shouldSuppressForegroundNotification(for: target) else {
                return [.banner, .sound, .badge]
            }
            return []
        }
    }

    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse
    ) async {
        guard let target = PushTapTarget.parse(userInfo: response.notification.request.content.userInfo) else {
            return
        }
        await MainActor.run {
            if let session {
                session.handleValidatedPushTap(target)
            } else {
                bufferedTapTarget = target
            }
        }
    }
}

@main
@MainActor
struct KoderaApp: App {
    @UIApplicationDelegateAdaptor(KoderaAppDelegate.self) private var appDelegate
    @StateObject private var session: AppSessionModel

    init() {
        let session = AppSessionModel(configuration: .bundled())
        _session = StateObject(wrappedValue: session)
        BGTaskScheduler.shared.register(forTaskWithIdentifier: MatrixBackgroundRefresh.identifier, using: nil) { [weak session] task in
            let run = MatrixBackgroundRefresh(task: task)
            task.expirationHandler = { run.expire() }
            Task { @MainActor in
                guard let session, session.canRunBackgroundRefresh else { run.complete(false); return }
                MatrixBackgroundRefresh.schedule(for: session)
                let worker = Task { await session.refreshStoredWorkspaces(fence: run.fence) }
                let cancellation = run.fence.registerCancellation { worker.cancel() }
                let success = await worker.value
                run.fence.unregisterCancellation(cancellation)
                run.complete(success)
                MatrixBackgroundRefresh.schedule(for: session)
            }
        }
    }

    var body: some Scene {
        WindowGroup {
            RootView(session: session)
                .onAppear { appDelegate.attach(session: session) }
                .onOpenURL { url in session.router.handleIncomingURL(url) }
                .onContinueUserActivity(NSUserActivityTypeBrowsingWeb) { activity in
                    if let url = activity.webpageURL { session.router.handleIncomingURL(url) }
                }
                .task { await retryRetirementWhenOnline() }
        }
    }

    private func retryRetirementWhenOnline() async {
        guard session.configuration.signIn != nil else { return }
        let monitor = NWPathMonitor()
        let (paths, updates) = AsyncStream.makeStream(of: Bool.self, bufferingPolicy: .bufferingNewest(1))
        monitor.pathUpdateHandler = { path in updates.yield(path.status == .satisfied) }
        updates.onTermination = { _ in monitor.cancel() }
        monitor.start(queue: DispatchQueue(label: "io.kodera.app.connectivity"))
        defer { monitor.cancel(); updates.finish() }
        var online = false
        for await reachable in paths {
            if reachable && !online && session.signOutFinishing { session.retrySignOut() }
            online = reachable
        }
    }
}

/// Organisation entry while signed out, the member screen while signed in.
@MainActor
struct RootView: View {
    @ObservedObject var session: AppSessionModel
    @Environment(\.colorScheme) private var systemColorScheme
    @AppStorage(ThemePreference.storageKey) private var themePreference: ThemePreference = .defaultPreference

    private var resolvedTheme: KoderaTheme {
        KoderaTheme(theme: themePreference.resolveTheme(systemColorScheme: systemColorScheme))
    }

    var body: some View {
        ZStack {
            switch session.phase {
            case .signedIn: SignedInView(session: session)
            // Launch resumes the session with a silent refresh, which can take a moment.
            case .restoring: RestoringView()
            case .signedOut, .signingIn: OrganisationEntryView(session: session)
            }
        }
        .preferredColorScheme(themePreference.preferredColorScheme)
        .background(ThemeInterfaceStyleBridge(style: themePreference.uiUserInterfaceStyle))
        .koderaTheme(resolvedTheme)
        .modifier(SceneLifecycleBridge(session: session))
        .task { await session.start() }
    }
}

/// Hands the window's scene phase to the session, unchanged: a system alert or the sign-in sheet (`.inactive`)
/// must not stop channel loads, only `.background` does (`AppSessionModel.handleScenePhase`). A modifier of its
/// own so tests drive this exact wiring with a scene phase of their choosing.
@MainActor
struct SceneLifecycleBridge: ViewModifier {
    @Environment(\.scenePhase) private var scenePhase
    let session: AppSessionModel

    func body(content: Content) -> some View {
        content
            .onAppear { session.handleScenePhase(scenePhase) }
            .onChange(of: scenePhase) { phase in
                session.handleScenePhase(phase)
                if phase == .background { MatrixBackgroundRefresh.schedule(for: session) }
            }
            .onDisappear { session.setForeground(false) }
    }
}

/// Shown while the stored session is resumed at launch, instead of an entry screen that would flash.
@MainActor
struct RestoringView: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.postAccessibilityAnnouncement) private var postAnnouncement
    @State private var isSlow: Bool
    let slowThreshold: Duration

    init(slowThreshold: Duration = .seconds(5), isSlowInitially: Bool = false) {
        self.slowThreshold = slowThreshold
        _isSlow = State(initialValue: isSlowInitially)
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        VStack(spacing: KoderaTokens.Space.s4) {
            KMarkTile(size: .lg)
                .accessibilityHidden(true)
            ProgressView("session.restoring")
                .koderaTextStyle(.body)
                .foregroundStyle(palette.ink2)
                .tint(palette.action)
                .accessibilityLabel(Text("session.restoring"))
            Text("session.restoring_slow")
                .koderaTextStyle(.footnote)
                .foregroundStyle(palette.ink2)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .opacity(isSlow ? 1 : 0)
                .accessibilityHidden(!isSlow)
        }
        .frame(maxWidth: KoderaTokens.Space.shellDocumentMaxWidth)
        .padding(KoderaTokens.Space.s5)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(palette.page.ignoresSafeArea())
        .task {
            guard !isSlow else { return }
            do {
                try await Task.sleep(for: slowThreshold)
                try Task.checkCancellation()
            } catch { return }
            isSlow = true
            postAnnouncement(NSAttributedString(
                string: NSLocalizedString("session.restoring_slow", comment: ""),
                attributes: [.accessibilitySpeechQueueAnnouncement: true]
            ))
        }
    }
}


/// A background run owns its cancellation fence and delivers one scheduler receipt, even on expiration.
final class MatrixBackgroundRefresh: @unchecked Sendable {
    static let identifier = "io.kodera.app.matrix-reexchange"
    let fence = SessionFence()
    private let lock = NSLock()
    private var completion: (@Sendable (Bool) -> Void)?

    init(completion: @escaping @Sendable (Bool) -> Void) {
        self.completion = completion
    }

    convenience init(task: BGTask) {
        let handle = BackgroundTaskReceipt(task: task)
        self.init { handle.task.setTaskCompleted(success: $0) }
    }

    func expire() {
        fence.invalidate()
        complete(false)
    }

    func complete(_ success: Bool) {
        let finish = lock.withLock {
            defer { completion = nil }
            return completion
        }
        finish?(success && !fence.isInvalidated)
    }

    @MainActor
    static func schedule(for session: AppSessionModel) {
        guard let date = session.nextBackgroundRefresh() else { return }
        let request = BGAppRefreshTaskRequest(identifier: identifier)
        request.earliestBeginDate = date
        try? BGTaskScheduler.shared.submit(request)
    }
}

/// BackgroundTasks delivers expiration off the main thread. The run serializes the one completion call.
private struct BackgroundTaskReceipt: @unchecked Sendable {
    let task: BGTask
}
