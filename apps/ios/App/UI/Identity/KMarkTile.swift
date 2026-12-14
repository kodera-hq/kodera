import SwiftUI

/// Standard square sizes for `KMarkTile` (32, 40, and 64 pt).
enum KMarkTileSize: String, CaseIterable, Identifiable, Sendable {
    case sm
    case md
    case lg

    var id: String { rawValue }

    var side: CGFloat {
        switch self {
        case .sm: KoderaTokens.Mobile.Avatar.md
        case .md: KoderaTokens.Mobile.Row.channel
        case .lg: KoderaTokens.Mobile.Avatar.xl
        }
    }

    var cornerRadius: CGFloat { side * 0.22 }
    var monogramSide: CGFloat { side * 0.60 }
}

/// Brand monogram tile rendered on opaque Noir 950 (`KoderaTokens.dark.page`) with
/// Givre/onInverse stroke regardless of the active light, dark, or black theme.
struct KMarkTile: View {
    static let tileBackground = KoderaTokens.dark.page
    static let monogramForeground = KoderaTokens.dark.onInverse

    let size: KMarkTileSize
    let accessibilityLabel: Text?

    init(size: KMarkTileSize = .md, accessibilityLabel: Text? = nil) {
        self.size = size
        self.accessibilityLabel = accessibilityLabel
    }

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: size.cornerRadius, style: .continuous)
        let tile = ZStack {
            shape.fill(Self.tileBackground)
            KoderaMonogram()
                .fill(Self.monogramForeground)
                .frame(width: size.monogramSide, height: size.monogramSide)
        }
        .frame(width: size.side, height: size.side)

        if let accessibilityLabel {
            tile.accessibilityElement(children: .ignore)
                .accessibilityLabel(accessibilityLabel)
        } else {
            tile.accessibilityHidden(true)
        }
    }
}
