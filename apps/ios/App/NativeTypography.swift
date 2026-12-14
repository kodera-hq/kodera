import SwiftUI
import UIKit

/// Bind generated asset names and token sizes to native Dynamic Type styles.
enum NativeTypography {
    static var title: Font {
        .custom(FontAssets.sansSemibold, size: KoderaTokens.FontSize.s2xl, relativeTo: .largeTitle)
    }
    static var heading: Font {
        .custom(FontAssets.sansSemibold, size: KoderaTokens.FontSize.xl, relativeTo: .title2)
    }
    static var body: Font {
        .custom(FontAssets.sansRegular, size: KoderaTokens.FontSize.lg, relativeTo: .body)
    }
    static var emphasis: Font {
        .custom(FontAssets.sansSemibold, size: KoderaTokens.FontSize.lg, relativeTo: .body)
    }
    static var caption: Font {
        .custom(FontAssets.sansRegular, size: KoderaTokens.FontSize.sm, relativeTo: .caption)
    }
    static var wordmark: Font {
        .custom(FontAssets.sansBold, size: KoderaTokens.FontSize.xl, relativeTo: .title2)
    }
    static var monoBody: Font {
        .custom(FontAssets.monoRegular, size: KoderaTokens.FontSize.md, relativeTo: .callout)
    }
    static var monoCaption: Font {
        .custom(FontAssets.monoRegular, size: KoderaTokens.FontSize.xs, relativeTo: .caption2)
    }

    static func assetName(for typography: KoderaTokens.Typography) -> String {
        if typography.family.primary == KoderaTokens.FontFamily.mono.primary {
            return FontAssets.monoRegular
        }
        switch typography.weight {
        case .medium: return FontAssets.sansMedium
        case .semibold: return FontAssets.sansSemibold
        case .bold, .heavy: return FontAssets.sansBold
        default: return FontAssets.sansRegular
        }
    }

    static func font(for typography: KoderaTokens.Typography) -> Font {
        .custom(assetName(for: typography), size: typography.size, relativeTo: typography.relativeTo)
    }

    static func uiTextStyle(for style: Font.TextStyle) -> UIFont.TextStyle {
        switch style {
        case .largeTitle: .largeTitle
        case .title: .title1
        case .title2: .title2
        case .title3: .title3
        case .headline: .headline
        case .subheadline: .subheadline
        case .body: .body
        case .callout: .callout
        case .footnote: .footnote
        case .caption: .caption1
        case .caption2: .caption2
        @unknown default: .body
        }
    }

    static func uiContentSizeCategory(for size: DynamicTypeSize) -> UIContentSizeCategory {
        switch size {
        case .xSmall: .extraSmall
        case .small: .small
        case .medium: .medium
        case .large: .large
        case .xLarge: .extraLarge
        case .xxLarge: .extraExtraLarge
        case .xxxLarge: .extraExtraExtraLarge
        case .accessibility1: .accessibilityMedium
        case .accessibility2: .accessibilityLarge
        case .accessibility3: .accessibilityExtraLarge
        case .accessibility4: .accessibilityExtraExtraLarge
        case .accessibility5: .accessibilityExtraExtraExtraLarge
        @unknown default: .large
        }
    }

    struct ScaledMetrics: Sendable {
        let scaledPointSize: CGFloat
        let naturalLineHeight: CGFloat
        let tracking: CGFloat
        let lineSpacing: CGFloat
    }

    /// Computes Dynamic-Type-scaled tracking and additional line spacing relative to the
    /// scaled font's natural `UIFont.lineHeight`, matching SwiftUI's `lineSpacing(_:)` semantics.
    ///
    /// Note (iOS 16 architectural floor): SwiftUI's `lineSpacing(_:)` only adds inter-line space
    /// and cannot compress below a font's intrinsic Core Text line height without clipping diacritics
    /// (e.g. bundled `Inter-SemiBold` at 30 pt has a 36.30 pt natural line height vs the 34 pt
    /// `largeTitle` target). Clamping at 0 keeps all 11 other roles exact while preserving French
    /// accented capitals (`É`, `À`, `Ç`) on `largeTitle`.
    static func scaledMetrics(
        for typography: KoderaTokens.Typography,
        dynamicTypeSize: DynamicTypeSize = .large
    ) -> ScaledMetrics {
        let textStyle = uiTextStyle(for: typography.relativeTo)
        let traits = UITraitCollection(preferredContentSizeCategory: uiContentSizeCategory(for: dynamicTypeSize))
        let baseFont = UIFont(name: assetName(for: typography), size: typography.size)
            ?? UIFont.preferredFont(forTextStyle: textStyle)
        let scaledFont = UIFontMetrics(forTextStyle: textStyle).scaledFont(for: baseFont, compatibleWith: traits)
        let targetLineHeight = scaledFont.pointSize * typography.lineHeight
        return ScaledMetrics(
            scaledPointSize: scaledFont.pointSize,
            naturalLineHeight: scaledFont.lineHeight,
            tracking: typography.tracking.points(for: scaledFont.pointSize),
            lineSpacing: max(0, targetLineHeight - scaledFont.lineHeight)
        )
    }

    static func lineSpacing(for typography: KoderaTokens.Typography, dynamicTypeSize: DynamicTypeSize = .large) -> CGFloat {
        scaledMetrics(for: typography, dynamicTypeSize: dynamicTypeSize).lineSpacing
    }

    static func trackingPoints(for typography: KoderaTokens.Typography, dynamicTypeSize: DynamicTypeSize = .large) -> CGFloat {
        scaledMetrics(for: typography, dynamicTypeSize: dynamicTypeSize).tracking
    }
}

/// Phase 1 mobile typography scale bound directly to generated `KoderaTokens.TextStyle`.
enum KoderaTextStyle: String, CaseIterable, Identifiable, Sendable {
    case largeTitle
    case title
    case headline
    case body
    case bodyCompact
    case author
    case callout
    case footnote
    case caption
    case sectionLabel
    case mono
    case monoCaption

    var id: String { rawValue }

    var token: KoderaTokens.Typography {
        switch self {
        case .largeTitle: KoderaTokens.TextStyle.largeTitle
        case .title: KoderaTokens.TextStyle.title
        case .headline: KoderaTokens.TextStyle.headline
        case .body: KoderaTokens.TextStyle.body
        case .bodyCompact: KoderaTokens.TextStyle.bodyCompact
        case .author: KoderaTokens.TextStyle.author
        case .callout: KoderaTokens.TextStyle.callout
        case .footnote: KoderaTokens.TextStyle.footnote
        case .caption: KoderaTokens.TextStyle.caption
        case .sectionLabel: KoderaTokens.TextStyle.sectionLabel
        case .mono: KoderaTokens.TextStyle.mono
        case .monoCaption: KoderaTokens.TextStyle.monoCaption
        }
    }

    var font: Font { NativeTypography.font(for: token) }

    func scaledMetrics(for dynamicTypeSize: DynamicTypeSize = .large) -> NativeTypography.ScaledMetrics {
        NativeTypography.scaledMetrics(for: token, dynamicTypeSize: dynamicTypeSize)
    }
}

private struct KoderaTextStyleModifier: ViewModifier {
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    let style: KoderaTextStyle

    func body(content: Content) -> some View {
        let metrics = style.scaledMetrics(for: dynamicTypeSize)
        content
            .font(style.font)
            .tracking(metrics.tracking)
            .lineSpacing(metrics.lineSpacing)
    }
}

extension View {
    func koderaTextStyle(_ style: KoderaTextStyle) -> some View {
        modifier(KoderaTextStyleModifier(style: style))
    }
}

extension KoderaTokens {
    static func activePalette(for colorScheme: ColorScheme) -> Palette {
        colorScheme == .dark ? dark : light
    }

    static func activeTheme(for colorScheme: ColorScheme) -> Theme {
        colorScheme == .dark ? .dark : .light
    }

    static func cielPalette(for colorScheme: ColorScheme) -> Palette {
        colorScheme == .dark ? cielNuit : ciel
    }

    static func cielTheme(for colorScheme: ColorScheme) -> Theme {
        colorScheme == .dark ? .cielNuit : .ciel
    }
}
