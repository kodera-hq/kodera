import Foundation
import LiveKit
import SwiftUI
#if os(iOS)
import UIKit
#endif

/// Handle-fenced registry of active LiveKit video tracks for SwiftUI tiles and PiP views.
///
/// Monotonic `bindingId` and non-nil `expectedHandle` lookups ensure an old connection can
/// never inject or overwrite video tracks in a replacement connection, and external callers
/// cannot bypass handle fencing or mutate bindings.
@MainActor
public final class LiveKitVideoTrackRegistry: ObservableObject {
    @Published public private(set) var bindingId: UInt64 = 0
    public private(set) var activeHandle: UUID?
    private var tracksByKey: [String: any VideoTrack] = [:]

    public init() {}

    public func track(forKey key: String, expectedHandle: UUID) -> (any VideoTrack)? {
        guard activeHandle == expectedHandle else {
            return nil
        }
        return tracksByKey[key]
    }

    internal func update(handle: UUID?, tracks: [String: any VideoTrack]) {
        bindingId &+= 1
        activeHandle = handle
        tracksByKey = tracks
    }

    internal func clear(forHandle expectedHandle: UUID? = nil) {
        if let expectedHandle, activeHandle != expectedHandle {
            return
        }
        bindingId &+= 1
        activeHandle = nil
        tracksByKey.removeAll()
    }
}

/// SwiftUI renderer for a single LiveKit video feed inside `VideoStageView`.
public struct LiveKitVideoStageTileView: View {
    @ObservedObject var registry: LiveKitVideoTrackRegistry
    let feedKey: String
    let expectedHandle: UUID?
    let isMirrored: Bool
    let isFill: Bool

    public init(
        registry: LiveKitVideoTrackRegistry,
        feedKey: String,
        expectedHandle: UUID?,
        isMirrored: Bool,
        isFill: Bool
    ) {
        self.registry = registry
        self.feedKey = feedKey
        self.expectedHandle = expectedHandle
        self.isMirrored = isMirrored
        self.isFill = isFill
    }

    public var body: some View {
        let _ = registry.bindingId
        if let expectedHandle,
           let track = registry.track(forKey: feedKey, expectedHandle: expectedHandle) {
            SwiftUIVideoView(
                track,
                layoutMode: isFill ? .fill : .fit,
                mirrorMode: isMirrored ? .mirror : .off,
                renderMode: .auto
            )
        } else {
            Color.clear
        }
    }
}

#if os(iOS)
/// UIKit `AVSampleBufferDisplayLayer`-backed LiveKit video view for Picture-in-Picture.
///
/// Always renders un-mirrored (`mirrorMode = .off`) and accepts only remote tracks passed by
/// `VoiceCallPiPController` with a non-nil active connection handle.
@MainActor
public final class LiveKitSampleBufferPiPView: UIView {
    private let videoView: VideoView

    public override init(frame: CGRect) {
        let view = VideoView(frame: frame)
        view.renderMode = .sampleBuffer
        view.mirrorMode = .off
        view.layoutMode = .fit
        view.translatesAutoresizingMaskIntoConstraints = false
        self.videoView = view
        super.init(frame: frame)
        backgroundColor = .clear
        addSubview(view)
        NSLayoutConstraint.activate([
            view.topAnchor.constraint(equalTo: topAnchor),
            view.bottomAnchor.constraint(equalTo: bottomAnchor),
            view.leadingAnchor.constraint(equalTo: leadingAnchor),
            view.trailingAnchor.constraint(equalTo: trailingAnchor),
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) is unavailable")
    }

    public func bind(
        registry: LiveKitVideoTrackRegistry,
        feedKey: String?,
        expectedHandle: UUID?,
        isScreenShare: Bool
    ) {
        guard let feedKey,
              let expectedHandle,
              let track = registry.track(forKey: feedKey, expectedHandle: expectedHandle) else {
            videoView.track = nil
            videoView.isHidden = true
            return
        }
        videoView.mirrorMode = .off
        videoView.layoutMode = isScreenShare ? .fit : .fill
        videoView.track = track
        videoView.isHidden = false
    }

    public func detach() {
        videoView.track = nil
        videoView.isHidden = true
    }
}
#endif
