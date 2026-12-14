import SwiftUI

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
