import SwiftUI

/// Semantic feedback tones for `KToast`.
enum KToastTone: String, CaseIterable, Identifiable, Sendable {
    case neutral
    case ok
    case warn
    case error

    var id: String { rawValue }

    var icon: KIconName {
        switch self {
        case .neutral: .info
        case .ok: .check
        case .warn, .error: .warning
        }
    }
}

/// Resolved token colors for `KToast` ensuring WCAG AA contrast (`>= 5.0:1`) across all 5 themes.
struct KToastColors: Equatable, Sendable {
    let background: Color
    let foreground: Color
    let border: Color

    static func resolve(tone: KToastTone, palette: KoderaTokens.Palette) -> KToastColors {
        switch tone {
        case .neutral:
            KToastColors(
                background: palette.inverse,
                foreground: palette.onInverse,
                border: palette.borderSoft
            )
        case .ok:
            KToastColors(
                background: palette.okSoft,
                foreground: palette.okInk,
                border: palette.okBorder
            )
        case .warn:
            KToastColors(
                background: palette.warnSoft,
                foreground: palette.warnInk,
                border: palette.warn
            )
        case .error:
            KToastColors(
                background: palette.badSoft,
                foreground: palette.badInk,
                border: palette.bad
            )
        }
    }
}

/// Transient feedback toast bound to `KoderaTokens.ElevationSet.*.overlay`, `Radius.md`,
/// `>= 44 pt` interactive hit targets, AX3 reflow, VoiceOver announcement, and Reduce Motion.
struct KToast: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.displayScale) private var displayScale
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.postAccessibilityAnnouncement) private var postAnnouncement

    let message: String
    let tone: KToastTone
    let actionLabel: String?
    let onAction: (() -> Void)?
    let onDismiss: (() -> Void)?
    let announcesOnAppear: Bool

    init(
        message: String,
        tone: KToastTone = .neutral,
        actionLabel: String? = nil,
        onAction: (() -> Void)? = nil,
        onDismiss: (() -> Void)? = nil,
        announcesOnAppear: Bool = true
    ) {
        self.message = message
        self.tone = tone
        self.actionLabel = actionLabel
        self.onAction = onAction
        self.onDismiss = onDismiss
        self.announcesOnAppear = announcesOnAppear
    }

    nonisolated static func showsAction(actionLabel: String?, hasHandler: Bool) -> Bool {
        guard hasHandler, let trimmed = actionLabel?.trimmingCharacters(in: .whitespacesAndNewlines) else {
            return false
        }
        return !trimmed.isEmpty
    }

    nonisolated static func usesSlideTransition(reduceMotion: Bool) -> Bool {
        !reduceMotion
    }

    nonisolated static func stacksAction(at dynamicTypeSize: DynamicTypeSize) -> Bool {
        dynamicTypeSize.isAccessibilitySize
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let colors = KToastColors.resolve(tone: tone, palette: palette)
        let shape = RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous)
        let overlayShadow = KCard<EmptyView>.resolvedElevation(kodera: kodera, colorScheme: colorScheme).overlay.first
        let cleanedAction = actionLabel?.trimmingCharacters(in: .whitespacesAndNewlines)
        let hasAction = Self.showsAction(actionLabel: actionLabel, hasHandler: onAction != nil)
        let stacksAction = Self.stacksAction(at: dynamicTypeSize) && hasAction

        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            HStack(alignment: dynamicTypeSize.isAccessibilitySize ? .top : .center, spacing: KoderaTokens.Space.s2) {
                KIcon(tone.icon, size: .md)
                    .foregroundStyle(colors.foreground)
                    .accessibilityHidden(true)
                    .padding(.top, dynamicTypeSize.isAccessibilitySize ? KoderaTokens.Space.s1 / 2 : 0)

                Text(verbatim: message)
                    .koderaTextStyle(.callout)
                    .foregroundStyle(colors.foreground)
                    .fixedSize(horizontal: false, vertical: true)
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)

                if !stacksAction, hasAction, let cleanedAction, let onAction {
                    toastActionButton(label: cleanedAction, colors: colors, action: onAction)
                }

                if let onDismiss {
                    toastDismissButton(colors: colors, action: onDismiss)
                }
            }

            if stacksAction, let cleanedAction, let onAction {
                toastActionButton(label: cleanedAction, colors: colors, action: onAction)
            }
        }
        .padding(.horizontal, KoderaTokens.Space.s3)
        .padding(.vertical, KoderaTokens.Space.s2)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background {
            if let overlayShadow {
                shape
                    .fill(colors.background)
                    .padding(max(0, -overlayShadow.spread))
                    .shadow(
                        color: overlayShadow.color,
                        radius: overlayShadow.blur / 2,
                        x: overlayShadow.offsetX,
                        y: overlayShadow.offsetY
                    )
            }
            shape.fill(colors.background)
        }
        .overlay {
            shape.strokeBorder(colors.border, lineWidth: kodera.metrics.hairline(displayScale: displayScale))
        }
        .transition(
            Self.usesSlideTransition(reduceMotion: reduceMotion)
                ? .move(edge: .bottom).combined(with: .opacity)
                : .opacity
        )
        .onAppear { announce(message) }
        .onChange(of: message) { newMessage in announce(newMessage) }
    }

    private func announce(_ text: String) {
        guard announcesOnAppear, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        postAnnouncement(text)
    }

    private func toastActionButton(
        label: String,
        colors: KToastColors,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            Text(verbatim: label)
                .koderaTextStyle(.author)
                .foregroundStyle(colors.foreground)
                .underline()
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, KoderaTokens.Space.s2)
                .kHitTarget()
        }
        .buttonStyle(.plain)
    }

    private func toastDismissButton(
        colors: KToastColors,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            KIcon(.close, size: .sm)
                .foregroundStyle(colors.foreground)
                .kHitTarget()
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text("kit.toast.dismiss"))
    }
}
