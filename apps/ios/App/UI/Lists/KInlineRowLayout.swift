import SwiftUI

/// Keeps inline detail within 42% of the content width and gives the heading the remaining space.
/// The children are the heading group, the inline detail, and an optional accessory.
struct KInlineRowLayout: Layout {
    let spacing: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let widths = widths(for: proposal.width, subviews: subviews)
        let height = zip(subviews, widths).map { subview, width in
            subview.sizeThatFits(ProposedViewSize(width: width, height: proposal.height)).height
        }.max() ?? 0
        return CGSize(width: widths.reduce(0, +) + totalSpacing(for: subviews), height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var x = bounds.minX
        for (subview, width) in zip(subviews, widths(for: bounds.width, subviews: subviews)) {
            subview.place(
                at: CGPoint(x: x, y: bounds.midY),
                anchor: .leading,
                proposal: ProposedViewSize(width: width, height: proposal.height)
            )
            x += width + spacing
        }
    }

    private func widths(for proposedWidth: CGFloat?, subviews: Subviews) -> [CGFloat] {
        let idealWidths = subviews.map { $0.sizeThatFits(.unspecified).width }
        guard idealWidths.count >= 2 else { return idealWidths }

        guard let proposed = proposedWidth, proposed.isFinite else { return idealWidths }
        let gaps = totalSpacing(for: subviews)
        let available = max(0, proposed - gaps - idealWidths.dropFirst(2).reduce(0, +))
        let detail = min(idealWidths[1], proposed * 0.42, available)
        return [available - detail, detail] + idealWidths.dropFirst(2)
    }

    private func totalSpacing(for subviews: Subviews) -> CGFloat {
        spacing * CGFloat(max(0, subviews.count - 1))
    }
}
