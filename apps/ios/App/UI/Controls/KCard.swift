import SwiftUI

/// Tokenized non-nested surface card consuming `surface`, `Radius.lg`, `borderSoft`,
/// and optional `elevation.raised` resolved from the same effective theme as the surface.
struct KCard<Content: View>: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.displayScale) private var displayScale

    let isElevated: Bool
    let contentPadding: CGFloat
    let content: Content

    init(
        isElevated: Bool = false,
        contentPadding: CGFloat = KoderaTokens.Space.s4,
        @ViewBuilder content: () -> Content
    ) {
        self.isElevated = isElevated
        self.contentPadding = contentPadding
        self.content = content()
    }

    static func resolvedElevation(kodera: KoderaTheme, colorScheme: ColorScheme) -> KoderaElevation {
        kodera.isExplicit ? kodera.elevation : KoderaTokens.activeTheme(for: colorScheme).elevation
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let shape = RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg, style: .continuous)
        let raisedLayer = isElevated ? Self.resolvedElevation(kodera: kodera, colorScheme: colorScheme).raised.first : nil

        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            content
        }
        .padding(contentPadding)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background {
            if let raisedLayer {
                shape
                    .fill(palette.surface)
                    .padding(max(0, -raisedLayer.spread))
                    .shadow(
                        color: raisedLayer.color,
                        radius: raisedLayer.blur / 2,
                        x: raisedLayer.offsetX,
                        y: raisedLayer.offsetY
                    )
            }
            shape.fill(palette.surface)
        }
        .overlay {
            shape.strokeBorder(palette.borderSoft, lineWidth: kodera.metrics.hairline(displayScale: displayScale))
        }
    }
}
