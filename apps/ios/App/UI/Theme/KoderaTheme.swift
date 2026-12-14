import SwiftUI

/// Generated elevation layers grouped by semantic depth for the active theme.
struct KoderaElevation: Sendable {
    let raised: [KoderaTokens.ShadowLayer]
    let overlay: [KoderaTokens.ShadowLayer]
    let drawer: [KoderaTokens.ShadowLayer]
    let dialog: [KoderaTokens.ShadowLayer]
}

extension KoderaTokens.Theme {
    var elevation: KoderaElevation {
        switch self {
        case .light:
            KoderaElevation(
                raised: KoderaTokens.ElevationSet.light.raised,
                overlay: KoderaTokens.ElevationSet.light.overlay,
                drawer: KoderaTokens.ElevationSet.light.drawer,
                dialog: KoderaTokens.ElevationSet.light.dialog
            )
        case .dark:
            KoderaElevation(
                raised: KoderaTokens.ElevationSet.dark.raised,
                overlay: KoderaTokens.ElevationSet.dark.overlay,
                drawer: KoderaTokens.ElevationSet.dark.drawer,
                dialog: KoderaTokens.ElevationSet.dark.dialog
            )
        case .black:
            KoderaElevation(
                raised: KoderaTokens.ElevationSet.black.raised,
                overlay: KoderaTokens.ElevationSet.black.overlay,
                drawer: KoderaTokens.ElevationSet.black.drawer,
                dialog: KoderaTokens.ElevationSet.black.dialog
            )
        case .ciel:
            KoderaElevation(
                raised: KoderaTokens.ElevationSet.ciel.raised,
                overlay: KoderaTokens.ElevationSet.ciel.overlay,
                drawer: KoderaTokens.ElevationSet.ciel.drawer,
                dialog: KoderaTokens.ElevationSet.ciel.dialog
            )
        case .cielNuit:
            KoderaElevation(
                raised: KoderaTokens.ElevationSet.cielNuit.raised,
                overlay: KoderaTokens.ElevationSet.cielNuit.overlay,
                drawer: KoderaTokens.ElevationSet.cielNuit.drawer,
                dialog: KoderaTokens.ElevationSet.cielNuit.dialog
            )
        }
    }
}

/// Tokenized mobile metrics bound directly to `KoderaTokens.Mobile`.
struct KoderaMetrics: Sendable {
    static let standard = KoderaMetrics()

    let avatarXS: CGFloat = KoderaTokens.Mobile.Avatar.xs
    let avatarSM: CGFloat = KoderaTokens.Mobile.Avatar.sm
    let avatarMD: CGFloat = KoderaTokens.Mobile.Avatar.md
    let avatarLG: CGFloat = KoderaTokens.Mobile.Avatar.lg
    let avatarXL: CGFloat = KoderaTokens.Mobile.Avatar.xl

    let iconSM: CGFloat = KoderaTokens.Mobile.Icon.sm
    let iconMD: CGFloat = KoderaTokens.Mobile.Icon.md
    let iconLG: CGFloat = KoderaTokens.Mobile.Icon.lg
    let iconXL: CGFloat = KoderaTokens.Mobile.Icon.xl

    let channelRowHeight: CGFloat = KoderaTokens.Mobile.Row.channel
    let listRowHeight: CGFloat = KoderaTokens.Mobile.Row.list
    let memberRowHeight: CGFloat = KoderaTokens.Mobile.Row.member
    let sectionHeaderHeight: CGFloat = KoderaTokens.Mobile.Row.sectionHeader

    let hitTargetMinimum: CGFloat = KoderaTokens.Mobile.HitTarget.minimum

    func hairline(displayScale: CGFloat) -> CGFloat {
        KoderaTokens.Mobile.Border.hairline(displayScale: displayScale)
    }
}

/// Complete resolved theme injected down the SwiftUI hierarchy via `EnvironmentValues.kodera`.
struct KoderaTheme: Sendable {
    let theme: KoderaTokens.Theme
    let palette: KoderaTokens.Palette
    let materials: KoderaTokens.Materials
    let elevation: KoderaElevation
    let metrics: KoderaMetrics
    let isExplicit: Bool

    init(theme: KoderaTokens.Theme = .defaultTheme, metrics: KoderaMetrics = .standard) {
        self.init(theme: theme, metrics: metrics, isExplicit: true)
    }

    private init(theme: KoderaTokens.Theme, metrics: KoderaMetrics, isExplicit: Bool) {
        self.theme = theme
        self.palette = theme.palette
        self.materials = theme.materials
        self.elevation = theme.elevation
        self.metrics = metrics
        self.isExplicit = isExplicit
    }

    static let `default` = KoderaTheme(theme: .defaultTheme, metrics: .standard, isExplicit: false)

    /// Uses the explicitly injected theme palette (including `.black`) when hosted under
    /// `.koderaTheme(_:)`, and falls back to `colorScheme` for standalone previews or snapshots.
    func resolvedPalette(for colorScheme: ColorScheme) -> KoderaTokens.Palette {
        isExplicit ? palette : KoderaTokens.activePalette(for: colorScheme)
    }
}

/// Motion helpers bound to `KoderaTokens.Duration`, `KoderaTokens.Easing`, and `KoderaTokens.Motion`.
enum KoderaMotion {
    static func timingCurve(
        _ curve: KoderaTokens.CubicBezier = KoderaTokens.Easing.out,
        duration: TimeInterval = KoderaTokens.Duration.base,
        reduceMotion: Bool
    ) -> Animation? {
        guard !reduceMotion else { return nil }
        return .timingCurve(curve.x1, curve.y1, curve.x2, curve.y2, duration: duration)
    }

    static func snappy(reduceMotion: Bool) -> Animation? {
        guard !reduceMotion else { return nil }
        return .spring(
            response: KoderaTokens.Motion.snappy.response,
            dampingFraction: KoderaTokens.Motion.snappy.dampingRatio
        )
    }

    static func gentle(reduceMotion: Bool) -> Animation? {
        guard !reduceMotion else { return nil }
        return .spring(
            response: KoderaTokens.Motion.gentle.response,
            dampingFraction: KoderaTokens.Motion.gentle.dampingRatio
        )
    }
}

private struct KoderaThemeEnvironmentKey: EnvironmentKey {
    static let defaultValue = KoderaTheme.default
}

extension EnvironmentValues {
    var kodera: KoderaTheme {
        get { self[KoderaThemeEnvironmentKey.self] }
        set { self[KoderaThemeEnvironmentKey.self] = newValue }
    }
}

extension View {
    func koderaTheme(_ theme: KoderaTheme) -> some View {
        environment(\.kodera, theme)
    }
}
