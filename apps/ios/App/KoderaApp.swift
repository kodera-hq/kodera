import SwiftUI

enum RootAppearance {
    static let colorScheme: ColorScheme = .dark
}

@main
@MainActor
struct KoderaApp: App {
    @StateObject private var session = AppSessionModel(configuration: .bundled())

    var body: some Scene {
        WindowGroup {
            RootView(session: session)
        }
    }
}

/// Organisation entry while signed out, the member screen while signed in.
@MainActor
struct RootView: View {
    @ObservedObject var session: AppSessionModel

    var body: some View {
        ZStack {
            switch session.phase {
            case .signedIn: SignedInView(session: session)
            // Launch resumes the session with a silent refresh, which can take a moment.
            case .restoring: RestoringView()
            case .signedOut, .signingIn: OrganisationEntryView(session: session)
            }
        }
        .preferredColorScheme(RootAppearance.colorScheme)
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
            .onChange(of: scenePhase) { phase in session.handleScenePhase(phase) }
            .onDisappear { session.setForeground(false) }
    }
}

/// Shown while the stored session is resumed at launch, instead of an entry screen that would flash.
@MainActor
struct RestoringView: View {
    @Environment(\.colorScheme) private var colorScheme

    private var palette: KoderaTokens.Palette {
        KoderaTokens.activePalette(for: colorScheme)
    }

    var body: some View {
        VStack(spacing: KoderaTokens.Space.s4) {
            Text("brand.name")
                .font(NativeTypography.wordmark)
                .foregroundStyle(palette.action)
                .accessibilityHidden(true)
            ProgressView("session.restoring")
                .font(NativeTypography.body)
                .foregroundStyle(palette.ink2)
                .tint(palette.action)
                .accessibilityLabel(Text("session.restoring"))
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(palette.page.ignoresSafeArea())
    }
}
