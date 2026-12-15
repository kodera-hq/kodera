import SwiftUI

/// Visual intent for `KSettingsRow`.
enum KSettingsRowRole: String, CaseIterable, Identifiable, Sendable {
    case standard
    case destructive

    var id: String { rawValue }
}

/// Trailing indicator options for `KSettingsRow`.
enum KSettingsRowAccessory: Equatable, Sendable {
    case none
    case chevron
    case checkmark
    case badge(Int)
}

/// Resolved token colors for `KSettingsRow`.
struct KSettingsRowColors: Equatable, Sendable {
    let title: Color
    let subtitle: Color
    let value: Color
    let iconTileBackground: Color
    let iconForeground: Color
    let accessory: Color
    let badgeBackground: Color
    let badgeForeground: Color

    static func resolve(
        role: KSettingsRowRole,
        accessory: KSettingsRowAccessory,
        isEnabled: Bool,
        palette: KoderaTokens.Palette
    ) -> KSettingsRowColors {
        guard isEnabled else {
            return KSettingsRowColors(
                title: palette.onDisabled,
                subtitle: palette.onDisabled,
                value: palette.onDisabled,
                iconTileBackground: palette.disabled,
                iconForeground: palette.onDisabled,
                accessory: palette.onDisabled,
                badgeBackground: palette.disabled,
                badgeForeground: palette.onDisabled
            )
        }

        let accessoryColor: Color = switch accessory {
        case .checkmark: palette.action
        case .chevron, .none, .badge: palette.ink3
        }

        return switch role {
        case .standard:
            KSettingsRowColors(
                title: palette.ink,
                subtitle: palette.ink3,
                value: palette.ink3,
                iconTileBackground: palette.muted,
                iconForeground: palette.ink2,
                accessory: accessoryColor,
                badgeBackground: palette.action,
                badgeForeground: palette.onInverse
            )
        case .destructive:
            KSettingsRowColors(
                title: palette.badInk,
                subtitle: palette.ink3,
                value: palette.ink3,
                iconTileBackground: palette.badSoft,
                iconForeground: palette.badInk,
                accessory: accessory == .checkmark ? palette.action : palette.badInk,
                badgeBackground: palette.action,
                badgeForeground: palette.onInverse
            )
        }
    }
}

private struct KSettingsRowButtonStyle: ButtonStyle {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    let visualEnabled: Bool

    func makeBody(configuration: Configuration) -> some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        configuration.label
            .background(configuration.isPressed && visualEnabled ? palette.muted.opacity(0.65) : .clear)
            .contentShape(Rectangle())
            .animation(
                KoderaMotion.timingCurve(duration: KoderaTokens.Duration.fast, reduceMotion: reduceMotion),
                value: configuration.isPressed
            )
    }
}

/// Standard `52 pt` row for `KListGroup` (`Vous`, appearance selector, channel info, menus).
///
/// Supports an optional `28 pt` leading icon tile (`Radius.sm`), title, subtitle, trailing
/// value (reflowed vertically at accessibility Dynamic Type sizes), and chevron/checkmark/badge
/// accessories.
struct KSettingsRow: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.isEnabled) private var environmentEnabled

    let title: String
    let subtitle: String?
    let value: String?
    let icon: KIconName?
    let role: KSettingsRowRole
    let accessory: KSettingsRowAccessory
    let isEnabled: Bool
    let action: (() -> Void)?

    init(
        title: String,
        subtitle: String? = nil,
        value: String? = nil,
        icon: KIconName? = nil,
        role: KSettingsRowRole = .standard,
        accessory: KSettingsRowAccessory = .none,
        isEnabled: Bool = true,
        action: (() -> Void)? = nil
    ) {
        self.title = title
        self.subtitle = subtitle
        self.value = value
        self.icon = icon
        self.role = role
        self.accessory = accessory
        self.isEnabled = isEnabled
        self.action = action
    }

    var body: some View {
        let effectiveEnabled = isEnabled && environmentEnabled
        let palette = kodera.resolvedPalette(for: colorScheme)
        let colors = KSettingsRowColors.resolve(
            role: role,
            accessory: accessory,
            isEnabled: effectiveEnabled,
            palette: palette
        )

        Group {
            if let action {
                Button(action: action) {
                    rowContent(colors: colors, isEnabled: effectiveEnabled)
                }
                .buttonStyle(KSettingsRowButtonStyle(visualEnabled: effectiveEnabled))
                .accessibilityElement(children: .combine)
                .accessibilityAddTraits(accessory == .checkmark ? [.isButton, .isSelected] : .isButton)
            } else {
                let staticState = Self.staticAccessibilityState(
                    accessory: accessory,
                    isEnabled: effectiveEnabled
                )
                rowContent(colors: colors, isEnabled: effectiveEnabled)
                    .accessibilityElement(children: .combine)
                    .accessibilityAddTraits(staticState.traits)
            }
        }
        .disabled(!effectiveEnabled)
    }

    struct StaticAccessibilityState: Equatable, Sendable {
        let isSelected: Bool
        let isNotEnabled: Bool

        var traits: AccessibilityTraits {
            isSelected ? .isSelected : []
        }
    }

    nonisolated static func staticAccessibilityState(
        accessory: KSettingsRowAccessory,
        isEnabled: Bool
    ) -> StaticAccessibilityState {
        StaticAccessibilityState(
            isSelected: accessory == .checkmark,
            isNotEnabled: !isEnabled
        )
    }

    private func rowContent(colors: KSettingsRowColors, isEnabled: Bool) -> some View {
        let cleanedValue = value?.trimmingCharacters(in: .whitespacesAndNewlines)
        let hasValue = cleanedValue.map { !$0.isEmpty } ?? false
        let stacksValue = dynamicTypeSize.isAccessibilitySize && hasValue

        let alignment: VerticalAlignment = dynamicTypeSize.isAccessibilitySize ? .top : .center
        let spacing = KoderaTokens.Space.s3
        let layout = hasValue && !stacksValue
            ? AnyLayout(KInlineRowLayout(spacing: spacing))
            : AnyLayout(HStackLayout(alignment: alignment, spacing: spacing))

        return layout {
            HStack(alignment: alignment, spacing: spacing) {
                if let icon {
                    ZStack {
                        RoundedRectangle(cornerRadius: KoderaTokens.Radius.sm, style: .continuous)
                            .fill(colors.iconTileBackground)
                        KIcon(icon, size: .sm)
                            .foregroundStyle(colors.iconForeground)
                    }
                    .frame(width: kodera.metrics.iconXL, height: kodera.metrics.iconXL)
                    .accessibilityHidden(true)
                }

                VStack(alignment: .leading, spacing: KoderaTokens.Space.s1 / 2) {
                    Text(verbatim: title)
                        .koderaTextStyle(.body)
                        .foregroundStyle(colors.title)
                        .fixedSize(horizontal: false, vertical: true)
                        .multilineTextAlignment(.leading)

                    if let subtitle, !subtitle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        Text(verbatim: subtitle)
                            .koderaTextStyle(.footnote)
                            .foregroundStyle(colors.subtitle)
                            .fixedSize(horizontal: false, vertical: true)
                            .multilineTextAlignment(.leading)
                    }

                    if stacksValue, let valueText = cleanedValue {
                        Text(verbatim: valueText)
                            .koderaTextStyle(.footnote)
                            .foregroundStyle(colors.value)
                            .fixedSize(horizontal: false, vertical: true)
                            .multilineTextAlignment(.leading)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .layoutPriority(1)
            }

            if !stacksValue, let valueText = cleanedValue, hasValue {
                Text(verbatim: valueText)
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(colors.value)
                    .lineLimit(1)
                    .truncationMode(.tail)
            }

            accessoryView(colors: colors, isEnabled: isEnabled)
        }
        .padding(.horizontal, KoderaTokens.Space.s4)
        .padding(.vertical, KoderaTokens.Space.s2)
        .frame(maxWidth: .infinity, minHeight: kodera.metrics.listRowHeight, alignment: .leading)
    }

    @ViewBuilder
    private func accessoryView(colors: KSettingsRowColors, isEnabled: Bool) -> some View {
        switch accessory {
        case .none:
            EmptyView()
        case .chevron:
            KIcon(.chevronRight, size: .sm)
                .foregroundStyle(colors.accessory)
        case .checkmark:
            KIcon(.check, size: .sm)
                .foregroundStyle(colors.accessory)
        case .badge(let count):
            if isEnabled {
                KMentionBadge(count: count)
            } else if let formatted = KBadgeFormatting.label(for: count) {
                Text(verbatim: formatted)
                    .koderaTextStyle(.caption)
                    .monospacedDigit()
                    .foregroundStyle(colors.badgeForeground)
                    .padding(.horizontal, KoderaTokens.Mobile.Badge.padX)
                    .frame(
                        minWidth: KoderaTokens.Mobile.Badge.minSize,
                        minHeight: KoderaTokens.Mobile.Badge.minSize
                    )
                    .background(colors.badgeBackground, in: Capsule())
            }
        }
    }
}
