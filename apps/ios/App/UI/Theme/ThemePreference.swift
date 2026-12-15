import SwiftUI
import UIKit

/// Persisted appearance choice for the iOS app.
///
/// Defaults to `.dark` (`KoderaTokens.Theme.defaultTheme`) so launch renders dark
/// regardless of the device setting unless the member chooses otherwise.
enum ThemePreference: String, CaseIterable, Identifiable, Sendable {
    case dark
    case black
    case light
    case system

    static let storageKey = "kodera.themePreference"
    static let defaultPreference: ThemePreference = .dark

    var id: String { rawValue }

    init(storedValue: String?) {
        guard let storedValue, let parsed = ThemePreference(rawValue: storedValue) else {
            self = .defaultPreference
            return
        }
        self = parsed
    }

    /// The SwiftUI `ColorScheme` override passed to `.preferredColorScheme(_:)`.
    /// Returns `nil` for `.system` so system chrome follows iOS appearance.
    var preferredColorScheme: ColorScheme? {
        switch self {
        case .dark, .black: .dark
        case .light: .light
        case .system: nil
        }
    }

    /// The UIKit interface style override applied to the hosting view controller.
    /// Returns `.unspecified` for `.system` so reverting from a forced theme restores iOS appearance.
    var uiUserInterfaceStyle: UIUserInterfaceStyle {
        switch self {
        case .dark, .black: .dark
        case .light: .light
        case .system: .unspecified
        }
    }

    /// Resolves the concrete generated token theme for a given system color scheme.
    func resolveTheme(systemColorScheme: ColorScheme) -> KoderaTokens.Theme {
        switch self {
        case .dark: .dark
        case .black: .black
        case .light: .light
        case .system: systemColorScheme == .dark ? .dark : .light
        }
    }
}

/// Synchronizes the nearest hosting view controller's `overrideUserInterfaceStyle` with `ThemePreference`.
/// Explicitly resetting to `.unspecified` reliably reverts back to the window/system appearance on iOS 16+
/// without tearing down SwiftUI state or dismissing presented sheets.
struct ThemeInterfaceStyleBridge: UIViewRepresentable {
    let style: UIUserInterfaceStyle

    func makeUIView(context: Context) -> BridgeView {
        let view = BridgeView()
        view.isHidden = true
        view.isUserInteractionEnabled = false
        view.desiredStyle = style
        return view
    }

    func updateUIView(_ uiView: BridgeView, context: Context) {
        uiView.desiredStyle = style
        uiView.applyIfAttached()
    }

    final class BridgeView: UIView {
        var desiredStyle: UIUserInterfaceStyle = .unspecified

        override func didMoveToWindow() {
            super.didMoveToWindow()
            applyIfAttached()
        }

        func applyIfAttached() {
            var responder: UIResponder? = next
            while let current = responder {
                if let controller = current as? UIViewController {
                    if controller.overrideUserInterfaceStyle != desiredStyle {
                        controller.overrideUserInterfaceStyle = desiredStyle
                        controller.setNeedsStatusBarAppearanceUpdate()
                    }
                    return
                }
                responder = current.next
            }
        }
    }
}
