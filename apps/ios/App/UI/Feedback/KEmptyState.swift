import SwiftUI

/// Centered empty-state layout with icon circle, headline, footnote copy, and optional CTA.
struct KEmptyState<Title: View>: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    let icon: KIconName
    let title: Title
    let message: Text?
    let actionLabel: Text?
    let isActionEnabled: Bool
    let onAction: (() -> Void)?

    init(
        icon: KIconName,
        title: Title,
        message: Text? = nil,
        actionLabel: Text? = nil,
        isActionEnabled: Bool = true,
        onAction: (() -> Void)? = nil
    ) {
        self.icon = icon
        self.title = title
        self.message = message
        self.actionLabel = actionLabel
        self.isActionEnabled = isActionEnabled
        self.onAction = onAction
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let circleSide = KoderaTokens.Mobile.Avatar.xl + KoderaTokens.Space.s2

        VStack(spacing: KoderaTokens.Space.s4) {
            ZStack {
                Circle()
                    .fill(palette.muted)
                    .frame(width: circleSide, height: circleSide)
                KIcon(icon, size: .xl)
                    .foregroundStyle(palette.ink3)
            }

            VStack(spacing: KoderaTokens.Space.s2) {
                title
                    .koderaTextStyle(.headline)
                    .foregroundStyle(palette.ink)
                    .multilineTextAlignment(.center)
                    .accessibilityAddTraits(.isHeader)

                if let message {
                    message
                        .koderaTextStyle(.footnote)
                        .foregroundStyle(palette.ink2)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }

            if let actionLabel, let onAction {
                KButton(actionLabel, variant: .primary, size: .lg, isEnabled: isActionEnabled, action: onAction)
            }
        }
        .padding(KoderaTokens.Space.s6)
        .frame(maxWidth: .infinity)
    }
}

/// Decorative loading placeholder bar that disables its pulse animation under Reduce Motion.
struct KSkeleton: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var isHighlighted = false

    let width: CGFloat?
    let height: CGFloat
    let cornerRadius: CGFloat
    let reduceMotionOverride: Bool?

    init(
        width: CGFloat? = nil,
        height: CGFloat = KoderaTokens.Space.s4,
        cornerRadius: CGFloat = KoderaTokens.Radius.sm,
        reduceMotionOverride: Bool? = nil
    ) {
        self.width = width
        self.height = height
        self.cornerRadius = cornerRadius
        self.reduceMotionOverride = reduceMotionOverride
    }

    nonisolated static func shouldAnimate(reduceMotion: Bool) -> Bool { !reduceMotion }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let effectiveReduceMotion = reduceMotionOverride ?? reduceMotion
        let animates = Self.shouldAnimate(reduceMotion: effectiveReduceMotion)
        let shape = RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)

        shape
            .fill(animates && isHighlighted ? palette.muted2 : palette.muted)
            .frame(width: width, height: height)
            .frame(maxWidth: width == nil ? .infinity : nil, alignment: .leading)
            .accessibilityHidden(true)
            .onAppear { syncAnimation(animates: animates) }
            .onChange(of: effectiveReduceMotion) { reduced in
                syncAnimation(animates: Self.shouldAnimate(reduceMotion: reduced))
            }
    }

    private func syncAnimation(animates: Bool) {
        guard animates else {
            withAnimation(nil) { isHighlighted = false }
            return
        }
        isHighlighted = false
        withAnimation(
            .easeInOut(duration: KoderaTokens.Duration.slow * 3)
                .repeatForever(autoreverses: true)
        ) {
            isHighlighted = true
        }
    }
}
