import AuthenticationServices
import KoderaClient
import KoderaDomain
import SwiftUI
import UIKit
import XCTest
@testable import Kodera

/// Real window and presentation checks. Optional local captures are coordinated with simctl;
/// CI runs these assertions without creating files or waiting for the capture coordinator.
@MainActor
final class RootAppearancePresentationTests: XCTestCase {
    func testEntryLight() async throws { try await entry(style: .light, size: .large, variant: "light") }
    func testEntryDark() async throws { try await entry(style: .dark, size: .large, variant: "dark") }
    func testEntryLarge() async throws {
        try await entry(style: .light, size: .accessibilityExtraLarge, variant: "large")
    }

    private func entry(style: UIUserInterfaceStyle, size: UIContentSizeCategory, variant: String) async throws {
        let fixture = try RootAppearanceFixture(signedIn: false)
        defer { fixture.cleanUp() }
        await fixture.start()
        let host = try makeHost(fixture, style: style, size: size)
        defer { host.close() }
        try await settle()
        assertDark(host)
        try await capture("entry-" + variant)
    }

    func testSignedInSurfacesUnderLightSystemSetting() async throws {
        let fixture = try RootAppearanceFixture(signedIn: true)
        defer { fixture.cleanUp() }
        await fixture.start()
        let host = try makeHost(fixture)
        defer { host.close() }
        try await settle()
        fixture.publishWorkspace()
        try await settle()
        assertDark(host)
        try await capture("channels-light")

        let tabs = try XCTUnwrap(descendant(UITabBarController.self, in: host.controller))
        tabs.selectedIndex = 2
        if let selected = tabs.selectedViewController {
            tabs.delegate?.tabBarController?(tabs, didSelect: selected)
        }
        try await settle()
        XCTAssertEqual(tabs.selectedIndex, 2)
        assertDark(host)
        try await capture("you-light")

        try await fixture.openConversation()
        try await settle()
        assertDark(host)
        try await capture("conversation-light")
    }

    func testInviteAndConversationSheetsInheritDark() async throws {
        let fixture = try RootAppearanceFixture(signedIn: true)
        defer { fixture.cleanUp() }
        await fixture.start()
        let presentation = AppearancePresentation()
        let host = try makeHost(fixture, presentation: presentation)
        defer { host.close() }
        try await settle()
        fixture.publishWorkspace()

        presentation.sheet = .invite
        try await settle()
        let invite = try XCTUnwrap(host.controller.presentedViewController)
        XCTAssertEqual(invite.traitCollection.userInterfaceStyle, .dark)
        try await capture("invite-light")
        let recipient = try XCTUnwrap(descendant(UITextField.self, in: invite.view))
        XCTAssertTrue(recipient.becomeFirstResponder())
        try await settle()
        XCTAssertEqual(recipient.traitCollection.userInterfaceStyle, .dark)
        try await capture("invite-keyboard-light")
        recipient.resignFirstResponder()
        presentation.sheet = nil
        try await settle()

        try await fixture.openConversation()
        presentation.sheet = .conversation
        try await settle()
        let conversation = try XCTUnwrap(host.controller.presentedViewController)
        XCTAssertEqual(conversation.traitCollection.userInterfaceStyle, .dark)
        try await capture("conversation-sheet-light")
        presentation.sheet = nil
        try await settle()

        let alert = UIAlertController(title: NSLocalizedString("brand.name", comment: ""),
                                      message: nil, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: NSLocalizedString("invite.close", comment: ""), style: .default))
        host.controller.present(alert, animated: false)
        try await settle()
        XCTAssertEqual(alert.traitCollection.userInterfaceStyle, .dark)
        try await capture("alert-light")
        alert.dismiss(animated: false)
    }

    func testSignInHandoffUnderLightSystemSetting() async throws {
        let fixture = try RootAppearanceFixture(signedIn: false)
        defer { fixture.cleanUp() }
        await fixture.start()
        let host = try makeHost(fixture)
        defer { host.close() }
        try await settle()
        assertDark(host)
        // The same system browser primitive as sign-in, with a reserved fixture domain.
        // Only its hand-off is shown; no consent, credentials or provider requests are supplied.
        let context = AppearanceAuthenticationContext(window: host.window)
        let browser = ASWebAuthenticationSession(
            url: try XCTUnwrap(URL(string: "https://identity.kodera.test/appearance")),
            callbackURLScheme: "io.kodera.app"
        ) { _, _ in }
        browser.presentationContextProvider = context
        defer { browser.cancel() }
        XCTAssertTrue(browser.start())
        try await settle()
        try await capture("signin-light")
    }

    private func makeHost(_ fixture: RootAppearanceFixture,
                          style: UIUserInterfaceStyle = .light,
                          size: UIContentSizeCategory = .large,
                          presentation: AppearancePresentation = AppearancePresentation()) throws -> AppearanceHost {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        // Light captures use the simulator's actual setting, like the app's window.
        // System presentations use the same window policy as the app.
        window.overrideUserInterfaceStyle = style == .light ? .unspecified : style
        let view = AppearanceRoot(fixture: fixture, presentation: presentation)
            .defaultAppStorage(fixture.defaults)
            .environment(\.locale, Locale(identifier: "en"))
            .environment(\.dynamicTypeSize, size == .accessibilityExtraLarge ? .accessibility3 : .large)
        let controller = UIHostingController(rootView: view)
        window.rootViewController = controller
        window.makeKeyAndVisible()
        return AppearanceHost(window: window, controller: controller, previous: previous)
    }

    private func assertDark(_ host: AppearanceHost, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertEqual(host.controller.traitCollection.userInterfaceStyle, .dark, file: file, line: line)
        XCTAssertEqual(host.window.windowScene?.statusBarManager?.statusBarStyle, .lightContent, file: file, line: line)
    }

    private func descendant<T: UIViewController>(_ type: T.Type, in controller: UIViewController) -> T? {
        if let result = controller as? T { return result }
        return controller.children.lazy.compactMap { self.descendant(type, in: $0) }.first
    }

    private func descendant<T: UIView>(_ type: T.Type, in view: UIView) -> T? {
        if let result = view as? T { return result }
        return view.subviews.lazy.compactMap { self.descendant(type, in: $0) }.first
    }

    private func settle() async throws { try await Task.sleep(for: .milliseconds(700)) }

    private func capture(_ state: String) async throws {
        guard ProcessInfo.processInfo.environment["THEME_CAPTURE"] == "1" else { return }
        let directory = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        let request = directory.appendingPathComponent("appearance-request")
        let acknowledgment = directory.appendingPathComponent("appearance-ack")
        try? FileManager.default.removeItem(at: acknowledgment)
        try Data(state.utf8).write(to: request, options: .atomic)
        defer { try? FileManager.default.removeItem(at: request) }
        let deadline = Date().addingTimeInterval(30)
        while Date() < deadline {
            if (try? String(contentsOf: acknowledgment, encoding: .utf8)) == state { return }
            try await Task.sleep(for: .milliseconds(100))
        }
        XCTFail("Local simctl capture was not acknowledged: " + state)
    }
}

@MainActor
private struct AppearanceHost {
    let window: UIWindow
    let controller: UIViewController
    let previous: UIWindow?
    func close() {
        window.isHidden = true
        window.rootViewController = nil
        previous?.makeKeyAndVisible()
    }
}

@MainActor
private final class AppearancePresentation: ObservableObject {
    enum Sheet: String, Identifiable { case invite, conversation; var id: String { rawValue } }
    @Published var sheet: Sheet?
}

@MainActor
private struct AppearanceRoot: View {
    let fixture: RootAppearanceFixture
    @ObservedObject var presentation: AppearancePresentation
    @StateObject private var invites = ChannelInviteCoordinator()

    var body: some View {
        RootView(session: fixture.session)
            .sheet(item: $presentation.sheet) { sheet in
                switch sheet {
                case .invite:
                    if let scope = try? ChannelInviteScope(
                        organisationId: fixture.organisation, channelId: fixture.channel.id,
                        channelName: fixture.channel.name, serverName: MatrixServerName("community.kodera.test")
                    ) {
                        ChannelInviteSheet(scope: scope, coordinator: invites, context: nil,
                                           onDismiss: { presentation.sheet = nil })
                    }
                case .conversation:
                    if let conversation = fixture.session.activeConversation {
                        ChannelConversationView(model: conversation, onBack: { presentation.sheet = nil })
                    }
                }
            }
    }
}

@MainActor
private final class AppearanceAuthenticationContext: NSObject, ASWebAuthenticationPresentationContextProviding {
    let window: UIWindow
    init(window: UIWindow) { self.window = window }
    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor { window }
}
