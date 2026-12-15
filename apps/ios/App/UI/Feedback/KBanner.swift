import SwiftUI
import UIKit

/// Semantic alert tones for `KBanner`.
enum KBannerTone: String, CaseIterable, Identifiable, Sendable {
    case info
    case warn
    case error
    case ok

    var id: String { rawValue }

    var defaultIcon: KIconName {
        switch self {
        case .info: .info
        case .warn, .error: .warning
        case .ok: .check
        }
    }

    func colors(in palette: KoderaTokens.Palette) -> (background: Color, foreground: Color) {
        switch self {
        case .info: (palette.accentSoft, palette.accentInk)
        case .warn: (palette.warnSoft, palette.warnInk)
        case .error: (palette.badSoft, palette.badInk)
        case .ok: (palette.okSoft, palette.okInk)
        }
    }
}

/// Inline status banner consuming semantic soft/ink token pairs and optional trailing action.
struct KBanner: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.postAccessibilityAnnouncement) private var postAnnouncement

    let message: Text
    let tone: KBannerTone
    let icon: KIconName?
    let actionLabel: Text?
    let isActionEnabled: Bool
    let onAction: (() -> Void)?
    let announcementText: String?
    let announcesOnAppear: Bool?

    init(
        _ message: Text,
        tone: KBannerTone = .info,
        icon: KIconName? = nil,
        actionLabel: Text? = nil,
        isActionEnabled: Bool = true,
        announcementText: String? = nil,
        announcesOnAppear: Bool? = nil,
        onAction: (() -> Void)? = nil
    ) {
        self.message = message
        self.tone = tone
        self.icon = icon
        self.actionLabel = actionLabel
        self.isActionEnabled = isActionEnabled
        self.announcementText = announcementText
        self.announcesOnAppear = announcesOnAppear
        self.onAction = onAction
    }

    init(
        _ message: String,
        tone: KBannerTone = .info,
        icon: KIconName? = nil,
        actionLabel: Text? = nil,
        isActionEnabled: Bool = true,
        announcesOnAppear: Bool? = nil,
        onAction: (() -> Void)? = nil
    ) {
        self.init(
            Text(verbatim: message),
            tone: tone,
            icon: icon,
            actionLabel: actionLabel,
            isActionEnabled: isActionEnabled,
            announcementText: message,
            announcesOnAppear: announcesOnAppear,
            onAction: onAction
        )
    }

    nonisolated static func shouldAnnounce(
        tone: KBannerTone,
        announcementText: String?,
        announcesOnAppear: Bool?
    ) -> Bool {
        guard let announcementText,
              !announcementText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            return false
        }
        return announcesOnAppear ?? (tone == .warn || tone == .error)
    }

    nonisolated static func stacksAction(at size: DynamicTypeSize) -> Bool { size.isAccessibilitySize }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let colors = tone.colors(in: palette)
        let shape = RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous)
        let stacks = Self.stacksAction(at: dynamicTypeSize)
        let layout = stacks
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: KoderaTokens.Space.s2))
            : AnyLayout(HStackLayout(alignment: .center, spacing: KoderaTokens.Space.s3))

        layout {
            HStack(alignment: .center, spacing: KoderaTokens.Space.s3) {
                KIcon(icon ?? tone.defaultIcon, size: .md)
                    .foregroundStyle(colors.foreground)

                message
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(colors.foreground)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }

            if let actionLabel, let onAction {
                KButton(actionLabel, variant: .tertiary, size: .sm, isEnabled: isActionEnabled, action: onAction)
            }
        }
        .padding(.horizontal, KoderaTokens.Space.s3)
        .padding(.vertical, KoderaTokens.Space.s2)
        .frame(minHeight: KoderaTokens.Mobile.Row.member)
        .background(colors.background, in: shape)
        .onAppear { announce(announcementText) }
        .onChange(of: announcementText) { newText in announce(newText) }
    }

    private func announce(_ text: String?) {
        guard let text,
              Self.shouldAnnounce(tone: tone, announcementText: text, announcesOnAppear: announcesOnAppear) else {
            return
        }
        postAnnouncement(NSAttributedString(string: text, attributes: [.accessibilitySpeechQueueAnnouncement: true]))
    }
}
