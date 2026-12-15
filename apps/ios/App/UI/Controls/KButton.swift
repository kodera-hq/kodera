import SwiftUI

/// Visual roles for `KButton`.
///
/// Primary actions use the monochrome `ink`/`page` surface pair (decision D2),
/// reserving the cobalt `action` accent for mentions, send, links, and focus.
enum KButtonVariant: String, CaseIterable, Identifiable, Sendable {
    case primary
    case secondary
    case tertiary
    case destructive

    var id: String { rawValue }
}

/// Visual height tiers for `KButton`.
///
/// Regardless of visual height, `KButton` always enforces at least the 44 pt iOS
/// touch target via `.kHitTarget()`.
enum KButtonSize: String, CaseIterable, Identifiable, Sendable {
    case lg
    case md
    case sm

    var id: String { rawValue }

    var minHeight: CGFloat {
        switch self {
        case .lg: KoderaTokens.Mobile.Row.member
        case .md: KoderaTokens.Mobile.Composer.attachSize
        case .sm: KoderaTokens.Mobile.Icon.xl
        }
    }

    var textStyle: KoderaTextStyle {
        switch self {
        case .lg: .headline
        case .md: .callout
        case .sm: .footnote
        }
    }

    var iconSize: KIconSize {
        switch self {
        case .lg, .md: .md
        case .sm: .sm
        }
    }

    var horizontalPadding: CGFloat {
        switch self {
        case .lg: KoderaTokens.Space.s4
        case .md: KoderaTokens.Space.s3
        case .sm: KoderaTokens.Space.s2
        }
    }
}

/// Resolved token colors for a `KButton` state.
struct KButtonColors: Equatable, Sendable {
    let background: Color
    let foreground: Color
    let border: Color?

    static func resolve(
        variant: KButtonVariant,
        isEnabled: Bool,
        palette: KoderaTokens.Palette
    ) -> KButtonColors {
        guard isEnabled else {
            return switch variant {
            case .tertiary:
                KButtonColors(background: .clear, foreground: palette.onDisabled, border: nil)
            case .primary, .secondary, .destructive:
                KButtonColors(background: palette.disabled, foreground: palette.onDisabled, border: nil)
            }
        }
        return switch variant {
        case .primary:
            KButtonColors(background: palette.ink, foreground: palette.page, border: nil)
        case .secondary:
            KButtonColors(background: palette.muted, foreground: palette.ink, border: palette.border)
        case .tertiary:
            KButtonColors(background: .clear, foreground: palette.ink, border: nil)
        case .destructive:
            KButtonColors(background: palette.badSoft, foreground: palette.badInk, border: nil)
        }
    }
}

private struct KButtonChromeStyle: ButtonStyle {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.displayScale) private var displayScale
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    let variant: KButtonVariant
    let size: KButtonSize
    let visualEnabled: Bool
    let fullWidth: Bool

    func makeBody(configuration: Configuration) -> some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let colors = KButtonColors.resolve(variant: variant, isEnabled: visualEnabled, palette: palette)
        let shape = RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous)

        configuration.label
            .koderaTextStyle(size.textStyle)
            .foregroundStyle(colors.foreground)
            .padding(.horizontal, size.horizontalPadding)
            .padding(.vertical, KoderaTokens.Space.s1)
            .frame(maxWidth: fullWidth ? .infinity : nil, minHeight: size.minHeight)
            .background(colors.background, in: shape)
            .overlay {
                if let border = colors.border {
                    shape.strokeBorder(border, lineWidth: kodera.metrics.hairline(displayScale: displayScale))
                }
            }
            .opacity(configuration.isPressed && visualEnabled ? 0.84 : 1.0)
            .animation(
                KoderaMotion.timingCurve(duration: KoderaTokens.Duration.fast, reduceMotion: reduceMotion),
                value: configuration.isPressed
            )
            .kHitTarget()
    }
}

/// Tokenized Phase 1 button component shared across iOS surfaces.
struct KButton: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.isEnabled) private var environmentIsEnabled

    let title: Text
    let variant: KButtonVariant
    let size: KButtonSize
    let leadingIcon: KIconName?
    let isLoading: Bool
    let loadingAccessibilityValue: Text
    let isEnabled: Bool
    let fullWidth: Bool
    let action: () -> Void

    init(
        _ title: Text,
        variant: KButtonVariant = .primary,
        size: KButtonSize = .lg,
        leadingIcon: KIconName? = nil,
        isLoading: Bool = false,
        loadingAccessibilityValue: Text = Text("kit.loading"),
        isEnabled: Bool = true,
        fullWidth: Bool = false,
        action: @escaping () -> Void
    ) {
        self.title = title
        self.variant = variant
        self.size = size
        self.leadingIcon = leadingIcon
        self.isLoading = isLoading
        self.loadingAccessibilityValue = loadingAccessibilityValue
        self.isEnabled = isEnabled
        self.fullWidth = fullWidth
        self.action = action
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let visualEnabled = isEnabled && environmentIsEnabled
        let interactiveEnabled = visualEnabled && !isLoading
        let colors = KButtonColors.resolve(variant: variant, isEnabled: visualEnabled, palette: palette)

        Button(action: action) {
            ZStack {
                HStack(spacing: KoderaTokens.Space.s2) {
                    if let leadingIcon {
                        KIcon(leadingIcon, size: size.iconSize)
                    }
                    title
                        .multilineTextAlignment(.center)
                }
                .opacity(isLoading ? 0 : 1)

                if isLoading {
                    ProgressView()
                        .tint(colors.foreground)
                        .accessibilityHidden(true)
                }
            }
        }
        .buttonStyle(
            KButtonChromeStyle(
                variant: variant,
                size: size,
                visualEnabled: visualEnabled,
                fullWidth: fullWidth
            )
        )
        .disabled(!interactiveEnabled)
        .accessibilityLabel(title)
        .accessibilityValue(isLoading ? loadingAccessibilityValue : Text(verbatim: ""))
    }
}

private struct KIconButtonChromeStyle: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let visualEnabled: Bool

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .opacity(configuration.isPressed && visualEnabled ? 0.84 : 1.0)
            .animation(
                KoderaMotion.timingCurve(duration: KoderaTokens.Duration.fast, reduceMotion: reduceMotion),
                value: configuration.isPressed
            )
    }
}

/// Resolved token colors for a `KIconButton` state.
struct KIconButtonColors: Equatable, Sendable {
    let foreground: Color
    let background: Color
    let border: Color?

    static func resolve(isSelected: Bool, isEnabled: Bool, palette: KoderaTokens.Palette) -> Self {
        guard isEnabled else {
            return Self(foreground: palette.onDisabled, background: .clear, border: nil)
        }
        return isSelected
            ? Self(foreground: palette.accentInk, background: palette.accentSoft, border: palette.accentInk)
            : Self(foreground: palette.ink2, background: .clear, border: nil)
    }
}

/// Compact 36 pt visual icon button inside a guaranteed 44 pt hit target.
///
/// Requires an explicit `accessibilityLabel` so icon-only controls always announce
/// their purpose to VoiceOver.
struct KIconButton: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.isEnabled) private var environmentIsEnabled
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    let icon: KIconName
    let accessibilityLabel: Text
    let isSelected: Bool
    let isEnabled: Bool
    let isRound: Bool
    let action: () -> Void

    init(
        _ icon: KIconName,
        accessibilityLabel: Text,
        isSelected: Bool = false,
        isEnabled: Bool = true,
        isRound: Bool = false,
        action: @escaping () -> Void
    ) {
        self.icon = icon
        self.accessibilityLabel = accessibilityLabel
        self.isSelected = isSelected
        self.isEnabled = isEnabled
        self.isRound = isRound
        self.action = action
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let effectiveEnabled = isEnabled && environmentIsEnabled
        let colors = KIconButtonColors.resolve(isSelected: isSelected, isEnabled: effectiveEnabled, palette: palette)
        let visualSize = KoderaTokens.Mobile.Composer.attachSize

        Button(action: action) {
            KIcon(icon, size: .md)
                .foregroundStyle(colors.foreground)
                .frame(width: visualSize, height: visualSize)
                .background {
                    if isRound {
                        chrome(Circle(), colors: colors)
                    } else {
                        chrome(RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous), colors: colors)
                    }
                }
                .kHitTarget()
        }
        .buttonStyle(KIconButtonChromeStyle(visualEnabled: effectiveEnabled))
        .disabled(!effectiveEnabled)
        .accessibilityLabel(accessibilityLabel)
        .accessibilityAddTraits(isSelected ? .isSelected : [])
        .animation(
            KoderaMotion.timingCurve(duration: KoderaTokens.Duration.fast, reduceMotion: reduceMotion),
            value: isSelected
        )
    }

    private func chrome(_ shape: some InsettableShape, colors: KIconButtonColors) -> some View {
        shape.fill(colors.background)
            .overlay {
                if let border = colors.border {
                    shape.strokeBorder(border, lineWidth: 1.5)
                }
            }
    }
}
