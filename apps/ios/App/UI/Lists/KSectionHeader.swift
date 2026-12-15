import SwiftUI

/// Collapsible or static section header for dense channel lists and grouped settings.
///
/// Renders uppercase `sectionLabel` typography (`12 pt` SemiBold, `+0.04 em` tracking) at
/// a compact `KoderaTokens.Mobile.Row.sectionHeader` (`32 pt`) visual rhythm while enforcing
/// the `44 pt` iOS minimum touch target whenever the header or its trailing action is interactive.
struct KSectionHeader: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.layoutDirection) private var layoutDirection

    let title: String
    let isCollapsed: Bool?
    let onToggle: (() -> Void)?
    let trailingIcon: KIconName
    let trailingAccessibilityLabel: Text?
    let onTrailingAction: (() -> Void)?

    init(
        _ title: String,
        isCollapsed: Bool? = nil,
        onToggle: (() -> Void)? = nil,
        trailingIcon: KIconName = .add,
        trailingAccessibilityLabel: Text? = nil,
        onTrailingAction: (() -> Void)? = nil
    ) {
        self.title = title
        self.isCollapsed = isCollapsed
        self.onToggle = onToggle
        self.trailingIcon = trailingIcon
        self.trailingAccessibilityLabel = trailingAccessibilityLabel
        self.onTrailingAction = onTrailingAction
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let showsTrailingAction = trailingAccessibilityLabel != nil && onTrailingAction != nil

        HStack(spacing: KoderaTokens.Space.s2) {
            if let onToggle {
                Button(action: onToggle) {
                    headerLabel(palette: palette)
                        .frame(maxWidth: .infinity, minHeight: kodera.metrics.sectionHeaderHeight, alignment: .leading)
                        .kHitTarget()
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(.isHeader)
                .accessibilityValue(collapsedAccessibilityValue)
            } else {
                headerLabel(palette: palette)
                    .frame(maxWidth: .infinity, minHeight: kodera.metrics.sectionHeaderHeight, alignment: .leading)
                    .accessibilityElement(children: .combine)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityValue(collapsedAccessibilityValue)
            }

            if showsTrailingAction, let trailingAccessibilityLabel, let onTrailingAction {
                KIconButton(
                    trailingIcon,
                    accessibilityLabel: trailingAccessibilityLabel,
                    action: onTrailingAction
                )
            }
        }
        .padding(.horizontal, KoderaTokens.Space.s4)
    }

    @ViewBuilder
    private func headerLabel(palette: KoderaTokens.Palette) -> some View {
        HStack(spacing: KoderaTokens.Space.s1) {
            if let isCollapsed {
                KIcon(.chevronDown, size: .sm)
                    .foregroundStyle(palette.ink3)
                    .rotationEffect(.degrees(Self.chevronRotationDegrees(
                        isCollapsed: isCollapsed,
                        layoutDirection: layoutDirection
                    )))
                    .animation(
                        KoderaMotion.timingCurve(duration: KoderaTokens.Duration.fast, reduceMotion: reduceMotion),
                        value: isCollapsed
                    )
            }

            Text(verbatim: title)
                .koderaTextStyle(.sectionLabel)
                .textCase(.uppercase)
                .foregroundStyle(palette.ink3)
                .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                .multilineTextAlignment(.leading)
        }
    }

    nonisolated static func chevronRotationDegrees(isCollapsed: Bool, layoutDirection: LayoutDirection) -> Double {
        guard isCollapsed else { return 0 }
        return layoutDirection == .rightToLeft ? 90 : -90
    }

    nonisolated static func accessibilityStateKey(isCollapsed: Bool?) -> String? {
        guard let isCollapsed else { return nil }
        return isCollapsed ? "kit.section.collapsed" : "kit.section.expanded"
    }

    private var collapsedAccessibilityValue: Text {
        guard let isCollapsed else { return Text(verbatim: "") }
        return isCollapsed ? Text("kit.section.collapsed") : Text("kit.section.expanded")
    }
}
