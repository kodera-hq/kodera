import SwiftUI
import KoderaClient
import KoderaMedia

/// Pure layout and gesture bounds for the adaptive video stage (unit-tested on simulator).
enum VideoStageLayout {
    static let maxGridTiles = 6
    static let minZoomScale: CGFloat = 1.0
    static let maxZoomScale: CGFloat = 4.0

    /// Adaptive column count for 1, 2, 4, and 6 video tiles across portrait and landscape.
    static func columns(feedCount: Int, isLandscape: Bool) -> Int {
        switch feedCount {
        case ...1:
            return 1
        case 2:
            return isLandscape ? 2 : 1
        case 3...4:
            return 2
        default:
            return isLandscape ? 3 : 2
        }
    }

    /// Grid-only mirroring for local front camera; spotlight and PiP are NEVER mirrored.
    static func shouldMirror(_ feed: VoiceVideoFeed, inSpotlight: Bool) -> Bool {
        !inSpotlight && feed.isLocal && feed.isMirrored
    }

    static func clampedZoomScale(_ proposed: CGFloat) -> CGFloat {
        min(maxZoomScale, max(minZoomScale, proposed))
    }

    static func clampedPanOffset(
        _ proposed: CGSize,
        scale: CGFloat,
        containerSize: CGSize
    ) -> CGSize {
        guard scale > minZoomScale, containerSize.width > 0, containerSize.height > 0 else {
            return .zero
        }
        let maxX = (containerSize.width * (scale - 1)) / 2
        let maxY = (containerSize.height * (scale - 1)) / 2
        return CGSize(
            width: min(maxX, max(-maxX, proposed.width)),
            height: min(maxY, max(-maxY, proposed.height))
        )
    }
}

/// Adaptive video stage supporting spotlight + receive-only screen share pinch-to-zoom (1x..4x)
/// and 1/2/4/6-tile portrait/landscape grids.
struct VideoStageView: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.verticalSizeClass) private var verticalSizeClass

    @ObservedObject var callSession: VoiceCallSession
    let videoTrackRegistry: LiveKitVideoTrackRegistry?

    @State private var screenZoomScale: CGFloat = 1.0
    @State private var screenZoomOffset: CGSize = .zero
    @State private var lastDragOffset: CGSize = .zero

    private var isLandscape: Bool {
        verticalSizeClass == .compact
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let feeds = callSession.videoFeeds
        if !feeds.isEmpty {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                if let spotlight = callSession.spotlightFeed {
                    spotlightLayout(spotlight: spotlight, allFeeds: feeds, palette: palette)
                } else {
                    gridLayout(feeds: feeds, palette: palette)
                }
            }
            .onChange(of: callSession.spotlightFeed?.key) { _ in
                resetZoom()
            }
        }
    }

    @ViewBuilder
    private func spotlightLayout(
        spotlight: VoiceVideoFeed,
        allFeeds: [VoiceVideoFeed],
        palette: KoderaTokens.Palette
    ) -> some View {
        let isPinned = callSession.pinnedFeedKey == spotlight.key
        let isScreenShare = spotlight.source == .screenShare
        let others = allFeeds.filter { $0.key != spotlight.key }

        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            ZStack(alignment: .topTrailing) {
                if isScreenShare {
                    zoomableScreenTile(feed: spotlight, palette: palette)
                } else {
                    videoTile(
                        feed: spotlight,
                        inSpotlight: true,
                        palette: palette
                    )
                    .aspectRatio(16 / 9, contentMode: .fit)
                }

                HStack(spacing: KoderaTokens.Space.s1) {
                    if isScreenShare && screenZoomScale > 1.01 {
                        Button(action: resetZoom) {
                            Text("voice.video_reset_zoom")
                                .koderaTextStyle(.caption)
                                .foregroundStyle(palette.onInverse)
                                .padding(.horizontal, KoderaTokens.Space.s2)
                                .padding(.vertical, KoderaTokens.Space.s1)
                                .background(palette.inverse, in: Capsule())
                        }
                        .buttonStyle(.plain)
                        .kHitTarget()
                    }

                    pinToggleButton(feed: spotlight, isPinned: isPinned, palette: palette)
                }
                .padding(KoderaTokens.Space.s2)
            }
            .clipShape(RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous))

            if !others.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: KoderaTokens.Space.s2) {
                        ForEach(others) { feed in
                            Button {
                                callSession.togglePin(for: feed.key)
                            } label: {
                                videoTile(
                                    feed: feed,
                                    inSpotlight: false,
                                    palette: palette
                                )
                                .frame(width: 132, height: 84)
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel(Text(verbatim: tileAccessibilityLabel(for: feed)))
                            .accessibilityHint(Text("voice.video_pin"))
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func zoomableScreenTile(
        feed: VoiceVideoFeed,
        palette: KoderaTokens.Palette
    ) -> some View {
        GeometryReader { geometry in
            let containerSize = geometry.size
            videoTile(feed: feed, inSpotlight: true, palette: palette)
                .scaleEffect(screenZoomScale)
                .offset(screenZoomOffset)
                .gesture(
                    MagnificationGesture()
                        .onChanged { value in
                            let nextScale = VideoStageLayout.clampedZoomScale(value)
                            screenZoomScale = nextScale
                            screenZoomOffset = VideoStageLayout.clampedPanOffset(
                                screenZoomOffset,
                                scale: nextScale,
                                containerSize: containerSize
                            )
                        }
                        .onEnded { value in
                            let settled = VideoStageLayout.clampedZoomScale(value)
                            screenZoomScale = settled
                            if settled <= VideoStageLayout.minZoomScale + 0.01 {
                                resetZoom()
                            } else {
                                screenZoomOffset = VideoStageLayout.clampedPanOffset(
                                    screenZoomOffset,
                                    scale: settled,
                                    containerSize: containerSize
                                )
                                lastDragOffset = screenZoomOffset
                            }
                        }
                )
                .simultaneousGesture(
                    DragGesture()
                        .onChanged { value in
                            guard screenZoomScale > VideoStageLayout.minZoomScale + 0.01 else { return }
                            let proposed = CGSize(
                                width: lastDragOffset.width + value.translation.width,
                                height: lastDragOffset.height + value.translation.height
                            )
                            screenZoomOffset = VideoStageLayout.clampedPanOffset(
                                proposed,
                                scale: screenZoomScale,
                                containerSize: containerSize
                            )
                        }
                        .onEnded { _ in
                            lastDragOffset = screenZoomOffset
                        }
                )
                .onTapGesture(count: 2) {
                    resetZoom()
                }
        }
        .aspectRatio(16 / 9, contentMode: .fit)
        .clipped()
    }

    @ViewBuilder
    private func gridLayout(
        feeds: [VoiceVideoFeed],
        palette: KoderaTokens.Palette
    ) -> some View {
        let visibleFeeds = Array(feeds.prefix(VideoStageLayout.maxGridTiles))
        let overflowCount = max(0, feeds.count - visibleFeeds.count)
        let columnCount = VideoStageLayout.columns(feedCount: visibleFeeds.count, isLandscape: isLandscape)
        let columns = Array(
            repeating: GridItem(.flexible(), spacing: KoderaTokens.Space.s2),
            count: columnCount
        )

        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            LazyVGrid(columns: columns, spacing: KoderaTokens.Space.s2) {
                ForEach(visibleFeeds) { feed in
                    Button {
                        callSession.togglePin(for: feed.key)
                    } label: {
                        videoTile(feed: feed, inSpotlight: false, palette: palette)
                            .aspectRatio(visibleFeeds.count == 1 ? 16 / 9 : 4 / 3, contentMode: .fit)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(Text(verbatim: tileAccessibilityLabel(for: feed)))
                    .accessibilityHint(Text("voice.video_pin"))
                }
            }

            if overflowCount > 0 {
                Text(verbatim: String.localizedStringWithFormat(
                    NSLocalizedString("voice.video_more_count", comment: ""),
                    overflowCount
                ))
                .koderaTextStyle(.caption)
                .foregroundStyle(palette.ink3)
            }
        }
    }

    @ViewBuilder
    private func videoTile(
        feed: VoiceVideoFeed,
        inSpotlight: Bool,
        palette: KoderaTokens.Palette
    ) -> some View {
        let speaking = callSession.activeSpeakerIds.contains(feed.userId)
        let shouldMirror = VideoStageLayout.shouldMirror(feed, inSpotlight: inSpotlight)

        ZStack(alignment: .bottomLeading) {
            palette.inverse2

            KAvatar(name: feed.displayName, identity: feed.userId, size: .lg)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .accessibilityHidden(true)

            if let registry = videoTrackRegistry {
                LiveKitVideoStageTileView(
                    registry: registry,
                    feedKey: feed.key,
                    expectedHandle: callSession.activeConnectionHandle,
                    isMirrored: shouldMirror,
                    isFill: feed.source == .camera
                )
            }

            HStack(spacing: KoderaTokens.Space.s1) {
                if feed.source == .screenShare {
                    Image(systemName: "rectangle.on.rectangle")
                        .resizable()
                        .aspectRatio(contentMode: .fit)
                        .frame(width: KoderaTokens.Mobile.Icon.sm, height: KoderaTokens.Mobile.Icon.sm)
                        .accessibilityHidden(true)
                }
                Text(verbatim: tileDisplayName(for: feed))
                    .koderaTextStyle(.caption)
                    .lineLimit(1)
            }
            .foregroundStyle(palette.onInverse)
            .padding(.horizontal, KoderaTokens.Space.s2)
            .padding(.vertical, KoderaTokens.Space.s1 / 2)
            .background(palette.inverse.opacity(0.85), in: Capsule())
            .padding(KoderaTokens.Space.s2)
        }
        .clipShape(RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous))
        .overlay {
            RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous)
                .stroke(speaking ? palette.ok : palette.border, lineWidth: speaking ? 2 : 1)
        }
    }

    @ViewBuilder
    private func pinToggleButton(
        feed: VoiceVideoFeed,
        isPinned: Bool,
        palette: KoderaTokens.Palette
    ) -> some View {
        Button {
            callSession.togglePin(for: feed.key)
        } label: {
            Image(systemName: isPinned ? "pin.fill" : "pin")
                .resizable()
                .aspectRatio(contentMode: .fit)
                .frame(width: KoderaTokens.Mobile.Icon.sm, height: KoderaTokens.Mobile.Icon.sm)
                .foregroundStyle(palette.onInverse)
                .padding(KoderaTokens.Space.s2)
                .background(palette.inverse.opacity(0.85), in: Circle())
        }
        .buttonStyle(.plain)
        .kHitTarget()
        .accessibilityLabel(Text(isPinned ? "voice.video_unpin" : "voice.video_pin"))
    }

    private func tileDisplayName(for feed: VoiceVideoFeed) -> String {
        if feed.source == .screenShare {
            return String.localizedStringWithFormat(
                NSLocalizedString("voice.video_screen_share_label", comment: ""),
                feed.displayName
            )
        }
        if feed.isLocal {
            return "\(feed.displayName) (\(NSLocalizedString("voice.participant_you", comment: "")))"
        }
        return feed.displayName
    }

    private func tileAccessibilityLabel(for feed: VoiceVideoFeed) -> String {
        tileDisplayName(for: feed)
    }

    private func resetZoom() {
        screenZoomScale = VideoStageLayout.minZoomScale
        screenZoomOffset = .zero
        lastDragOffset = .zero
    }
}
