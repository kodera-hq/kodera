import SwiftUI

/// Formatting helper shared by unread/mention badge counters.
enum KBadgeFormatting {
    static let maxDisplayedCount = 99

    /// Returns `nil` when `count <= 0`, `"99+"` above 99, otherwise the decimal string.
    static func label(for count: Int) -> String? {
        guard count > 0 else { return nil }
        return count > maxDisplayedCount ? "\(maxDisplayedCount)+" : "\(count)"
    }
}

/// Unread indicator dot bound to `KoderaTokens.Mobile.Badge.dot` (`8 pt`, `palette.ink`).
struct KUnreadDot: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    let accessibilityLabel: Text?

    init(accessibilityLabel: Text? = nil) {
        self.accessibilityLabel = accessibilityLabel
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let dot = Circle()
            .fill(palette.ink)
            .frame(width: KoderaTokens.Mobile.Badge.dot, height: KoderaTokens.Mobile.Badge.dot)

        if let accessibilityLabel {
            dot
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(accessibilityLabel)
        } else {
            dot.accessibilityHidden(true)
        }
    }
}

/// Mention counter capsule bound to `KoderaTokens.Mobile.Badge` using the cobalt `action`
/// surface and `onInverse` tabular figures (D-badge decision).
struct KMentionBadge: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    let count: Int
    let accessibilityLabel: Text?

    init(count: Int, accessibilityLabel: Text? = nil) {
        self.count = count
        self.accessibilityLabel = accessibilityLabel
    }

    var body: some View {
        if let formatted = KBadgeFormatting.label(for: count) {
            let palette = kodera.resolvedPalette(for: colorScheme)
            let badge = Text(verbatim: formatted)
                .koderaTextStyle(.caption)
                .monospacedDigit()
                .foregroundStyle(palette.onInverse)
                .padding(.horizontal, KoderaTokens.Mobile.Badge.padX)
                .frame(minWidth: KoderaTokens.Mobile.Badge.minSize, minHeight: KoderaTokens.Mobile.Badge.minSize)
                .background(palette.action, in: Capsule())

            if let accessibilityLabel {
                badge
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(accessibilityLabel)
            } else {
                badge
            }
        }
    }
}
