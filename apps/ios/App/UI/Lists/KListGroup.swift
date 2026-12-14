import SwiftUI

/// Physical 1px hairline separator for rows inside `KListGroup`.
struct KListDivider: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.displayScale) private var displayScale

    let insetLeading: CGFloat

    init(insetLeading: CGFloat = KoderaTokens.Space.s4) {
        self.insetLeading = insetLeading
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        Rectangle()
            .fill(palette.borderSoft)
            .frame(height: kodera.metrics.hairline(displayScale: displayScale))
            .padding(.leading, insetLeading)
            .accessibilityHidden(true)
    }
}

/// Grouped surface container for settings and profile lists (`Vous`, workspace menus).
///
/// Renders a single non-nested `surface` card (`Radius.lg`, `16 pt`) with a 1px physical
/// `borderSoft` hairline, optional `KSectionHeader`, and optional `footnote` footer.
struct KListGroup<Content: View>: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.displayScale) private var displayScale

    let header: String?
    let footer: String?
    let content: Content

    init(
        header: String? = nil,
        footer: String? = nil,
        @ViewBuilder content: () -> Content
    ) {
        self.header = header
        self.footer = footer
        self.content = content()
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let shape = RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg, style: .continuous)

        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            if let header, !header.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                KSectionHeader(header)
            }

            VStack(spacing: 0) {
                content
            }
            .frame(maxWidth: .infinity)
            .background(palette.surface, in: shape)
            .clipShape(shape)
            .overlay {
                shape.strokeBorder(
                    palette.borderSoft,
                    lineWidth: kodera.metrics.hairline(displayScale: displayScale)
                )
            }

            if let footer, !footer.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                Text(verbatim: footer)
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(palette.ink3)
                    .padding(.horizontal, KoderaTokens.Space.s4)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }
}
