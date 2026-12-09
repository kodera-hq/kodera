import SnapshotTesting
import SwiftUI
import UIKit
import XCTest
@testable import Kodera

/// Witness of the snapshot harness: one small token-driven view, the monogram
/// tile, in the three variants every UI pull request captures (dark, light,
/// Accessibility Extra Large). Real screens get their own suites from wave V2.
///
/// References live in `__Snapshots__/` next to this file and are read from the
/// source tree, never from the test bundle (`project.yml` excludes them from
/// the bundle). They are recorded only locally, with `SNAPSHOT_RECORD=1` in the
/// test runner's environment; anywhere else a missing reference fails.
@MainActor
final class WitnessSnapshotTests: XCTestCase {
    func testMonogramTile() {
        let variants: [(name: String, style: UIUserInterfaceStyle, size: UIContentSizeCategory)] = [
            ("dark", .dark, .large),
            ("light", .light, .large),
            ("large", .dark, .accessibilityExtraLarge),
        ]
        for variant in variants {
            KoderaSnapshot.assert(
                WitnessMonogramTile(),
                canvas: WitnessMonogramTile.canvas(for: variant.size),
                style: variant.style,
                contentSize: variant.size,
                named: variant.name
            )
        }
    }

    func testRecordingStripsEveryForbiddenChunk() throws {
        let image = UIGraphicsImageRenderer(size: CGSize(width: 2, height: 2)).image { context in
            UIColor.black.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 2, height: 2))
        }
        let clean = try XCTUnwrap(image.pngData())
        var tainted = clean.prefix(8 + 25) // signature + IHDR chunk
        for type in SnapshotPNG.forbiddenChunkTypes {
            tainted.append(SnapshotPNG.chunk(type: type, payload: Data("witness".utf8)))
        }
        tainted.append(clean.dropFirst(8 + 25))
        let stripped = SnapshotPNG.strippingForbiddenChunks(Data(tainted))

        XCTAssertEqual(Set(SnapshotPNG.chunkTypes(in: Data(tainted))).intersection(SnapshotPNG.forbiddenChunkTypes).count,
                       SnapshotPNG.forbiddenChunkTypes.count)
        XCTAssertTrue(Set(SnapshotPNG.chunkTypes(in: stripped)).isDisjoint(with: SnapshotPNG.forbiddenChunkTypes))
        XCTAssertEqual(SnapshotPNG.chunkTypes(in: stripped), SnapshotPNG.chunkTypes(in: clean).filter {
            !SnapshotPNG.forbiddenChunkTypes.contains($0)
        })
        XCTAssertNotNil(UIImage(data: stripped))
    }
}

/// The monogram on its tile, as the sign-in emblem draws it: tokens only. The
/// tile side follows Dynamic Type, so the large variant proves the content
/// size trait reaches SwiftUI.
private struct WitnessMonogramTile: View {
    static let baseSide = KoderaTokens.Space.s12 + KoderaTokens.Space.s4

    /// The fixed canvas for one content size: the scaled tile plus a small
    /// margin. Keeping the tile most of the canvas means a one-point change in
    /// the tile moves more than the 1% of pixels the precision tolerates.
    static func canvas(for contentSize: UIContentSizeCategory) -> CGSize {
        let traits = UITraitCollection(preferredContentSizeCategory: contentSize)
        let side = UIFontMetrics(forTextStyle: .title1).scaledValue(for: baseSide, compatibleWith: traits).rounded(.up)
            + 2 * KoderaTokens.Space.s2
        return CGSize(width: side, height: side)
    }

    @Environment(\.colorScheme) private var colorScheme
    @ScaledMetric(relativeTo: .title) private var side = WitnessMonogramTile.baseSide

    var body: some View {
        let palette = KoderaTokens.activePalette(for: colorScheme)
        KoderaMonogram()
            .fill(palette.ink)
            .padding(KoderaTokens.Space.s4)
            .frame(width: side, height: side)
            .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg))
            .overlay(
                RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg)
                    .strokeBorder(palette.border)
            )
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(palette.page)
    }
}
