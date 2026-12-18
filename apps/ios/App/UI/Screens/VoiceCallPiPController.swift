@preconcurrency import AVKit
import SwiftUI
import UIKit
import KoderaClient
import KoderaMedia

/// Pure Picture-in-Picture eligibility and privacy policy (unit-tested on simulator).
enum VoiceCallPiPPolicy {
    /// Neutral placeholder copy shown when remote video ends while PiP is open.
    /// Never reveals channel names, workspace names, or local self-preview.
    static let neutralPlaceholderKey = "voice.pip_placeholder"

    /// 16:9 tokenized PiP content size (`192 x 108`).
    static let preferredContentSize = CGSize(
        width: KoderaTokens.Space.s12 * 4,
        height: KoderaTokens.Space.s12 * 2 + KoderaTokens.Space.s3
    )

    /// PiP auto-starts on background ONLY when a call is active and a qualifying remote video feed exists.
    static func qualifyingFeed(
        isCallActive: Bool,
        feeds: [VoiceVideoFeed],
        pinnedFeedKey: String?
    ) -> VoiceVideoFeed? {
        guard isCallActive else { return nil }
        let feed = VoiceCallSession.resolvePiPFeed(from: feeds, pinnedFeedKey: pinnedFeedKey)
        guard let feed, !feed.isLocal else { return nil }
        return feed
    }

    static func shouldAutoStart(
        isCallActive: Bool,
        feeds: [VoiceVideoFeed],
        pinnedFeedKey: String?
    ) -> Bool {
        qualifyingFeed(isCallActive: isCallActive, feeds: feeds, pinnedFeedKey: pinnedFeedKey) != nil
    }
}

/// Immutable call-ID-bound delegate adapter so late PiP callbacks from call A can NEVER
/// read or mutate call B's state.
@MainActor
private final class CallBoundPiPDelegate: NSObject, @preconcurrency AVPictureInPictureControllerDelegate {
    let callId: UUID
    private weak var callSession: VoiceCallSession?
    private let onRestoreCallSheet: () -> Void

    init(
        callId: UUID,
        callSession: VoiceCallSession,
        onRestoreCallSheet: @escaping () -> Void
    ) {
        self.callId = callId
        self.callSession = callSession
        self.onRestoreCallSheet = onRestoreCallSheet
        super.init()
    }

    func pictureInPictureControllerWillStartPictureInPicture(
        _ pictureInPictureController: AVPictureInPictureController
    ) {
        let boundId = callId
        callSession?.setPiPActiveSync(true, forCallId: boundId)
        Task { @MainActor [weak self] in
            await self?.callSession?.setPiPActive(true, forCallId: boundId)
        }
    }

    func pictureInPictureControllerDidStartPictureInPicture(
        _ pictureInPictureController: AVPictureInPictureController
    ) {
        let boundId = callId
        callSession?.setPiPActiveSync(true, forCallId: boundId)
        Task { @MainActor [weak self] in
            await self?.callSession?.setPiPActive(true, forCallId: boundId)
        }
    }

    func pictureInPictureControllerDidStopPictureInPicture(
        _ pictureInPictureController: AVPictureInPictureController
    ) {
        let boundId = callId
        Task { @MainActor [weak self] in
            await self?.callSession?.setPiPActive(false, forCallId: boundId)
        }
    }

    func pictureInPictureController(
        _ pictureInPictureController: AVPictureInPictureController,
        failedToStartPictureInPictureWithError error: any Error
    ) {
        let boundId = callId
        Task { @MainActor [weak self] in
            await self?.callSession?.setPiPActive(false, forCallId: boundId)
        }
    }

    func pictureInPictureController(
        _ pictureInPictureController: AVPictureInPictureController,
        restoreUserInterfaceForPictureInPictureStopWithCompletionHandler completionHandler: @escaping (Bool) -> Void
    ) {
        if callSession?.activeCallId == callId {
            onRestoreCallSheet()
        }
        completionHandler(true)
    }
}

/// Manages iOS `AVPictureInPictureController` with `AVPictureInPictureVideoCallViewController`
/// for active remote video feeds in voice/video calls. Each call lifecycle binds an immutable
/// `CallBoundPiPDelegate` so callbacks are permanently fenced to their originating `callId`.
@MainActor
final class VoiceCallPiPController {
    private let callViewController: AVPictureInPictureVideoCallViewController
    private let sampleBufferView: LiveKitSampleBufferPiPView
    private let placeholderLabel: UILabel
    private var pipController: AVPictureInPictureController?
    private var boundDelegate: CallBoundPiPDelegate?
    private weak var callSession: VoiceCallSession?

    init() {
        let vc = AVPictureInPictureVideoCallViewController()
        vc.preferredContentSize = VoiceCallPiPPolicy.preferredContentSize
        let videoView = LiveKitSampleBufferPiPView()
        videoView.translatesAutoresizingMaskIntoConstraints = false

        let label = UILabel()
        label.translatesAutoresizingMaskIntoConstraints = false
        label.text = NSLocalizedString(VoiceCallPiPPolicy.neutralPlaceholderKey, comment: "")
        label.textAlignment = .center
        label.numberOfLines = 2
        label.adjustsFontForContentSizeCategory = true
        label.font = UIFont.preferredFont(forTextStyle: .footnote)
        label.textColor = UIColor(KoderaTokens.dark.onInverse)
        label.isHidden = true

        self.callViewController = vc
        self.sampleBufferView = videoView
        self.placeholderLabel = label

        vc.view.backgroundColor = UIColor(KoderaTokens.dark.inverse)
        vc.view.addSubview(label)
        vc.view.addSubview(videoView)
        NSLayoutConstraint.activate([
            videoView.topAnchor.constraint(equalTo: vc.view.topAnchor),
            videoView.bottomAnchor.constraint(equalTo: vc.view.bottomAnchor),
            videoView.leadingAnchor.constraint(equalTo: vc.view.leadingAnchor),
            videoView.trailingAnchor.constraint(equalTo: vc.view.trailingAnchor),
            label.centerXAnchor.constraint(equalTo: vc.view.centerXAnchor),
            label.centerYAnchor.constraint(equalTo: vc.view.centerYAnchor),
            label.leadingAnchor.constraint(greaterThanOrEqualTo: vc.view.leadingAnchor, constant: KoderaTokens.Space.s2),
            label.trailingAnchor.constraint(lessThanOrEqualTo: vc.view.trailingAnchor, constant: -KoderaTokens.Space.s2),
        ])
    }

    func attach(
        sourceView: UIView,
        callSession: VoiceCallSession,
        onRestoreCallSheet: @escaping () -> Void
    ) {
        self.callSession = callSession
        guard let callId = callSession.activeCallId else {
            stopIfActive()
            return
        }

        // Never overwrite an existing call's bound callId in place: tear down and bind a fresh
        // immutable delegate whenever the active callId changes.
        if let existing = boundDelegate, existing.callId != callId {
            stopIfActive()
        }

        guard AVPictureInPictureController.isPictureInPictureSupported() else { return }
        if pipController == nil || boundDelegate?.callId != callId {
            let delegate = CallBoundPiPDelegate(
                callId: callId,
                callSession: callSession,
                onRestoreCallSheet: onRestoreCallSheet
            )
            let contentSource = AVPictureInPictureController.ContentSource(
                activeVideoCallSourceView: sourceView,
                contentViewController: callViewController
            )
            let controller = AVPictureInPictureController(contentSource: contentSource)
            controller.delegate = delegate
            controller.canStartPictureInPictureAutomaticallyFromInline = false
            self.boundDelegate = delegate
            self.pipController = controller
        }
    }

    func update(
        callSession: VoiceCallSession,
        registry: LiveKitVideoTrackRegistry?
    ) {
        self.callSession = callSession
        guard let callId = callSession.activeCallId, boundDelegate?.callId == callId || pipController == nil else {
            stopIfActive()
            return
        }
        let feed = VoiceCallPiPPolicy.qualifyingFeed(
            isCallActive: callSession.isActive,
            feeds: callSession.videoFeeds,
            pinnedFeedKey: callSession.pinnedFeedKey
        )
        let hasQualifyingRemote = feed != nil && registry != nil && callSession.activeConnectionHandle != nil
        let isPiPSupported = pipController != nil
        pipController?.canStartPictureInPictureAutomaticallyFromInline = hasQualifyingRemote
        callSession.setPiPAutoStartReady(hasQualifyingRemote && isPiPSupported, forCallId: callId)

        if let feed, let registry {
            sampleBufferView.bind(
                registry: registry,
                feedKey: feed.key,
                expectedHandle: callSession.activeConnectionHandle,
                isScreenShare: feed.source == .screenShare
            )
            placeholderLabel.isHidden = true
        } else {
            sampleBufferView.detach()
            placeholderLabel.text = NSLocalizedString(VoiceCallPiPPolicy.neutralPlaceholderKey, comment: "")
            placeholderLabel.isHidden = false
            if !callSession.isActive, pipController?.isPictureInPictureActive == true {
                pipController?.stopPictureInPicture()
            }
        }
    }

    func stopIfActive() {
        let oldCallId = boundDelegate?.callId
        callSession?.setPiPAutoStartReady(false, forCallId: oldCallId)
        callSession?.setPiPActiveSync(false, forCallId: oldCallId)
        sampleBufferView.detach()
        pipController?.canStartPictureInPictureAutomaticallyFromInline = false
        if pipController?.isPictureInPictureActive == true {
            pipController?.stopPictureInPicture()
        }
        pipController?.delegate = nil
        pipController = nil
        boundDelegate = nil
    }
}

/// Invisible UIKit source-view host mounted inside `SignedInView` while a voice/video call is active
/// so inline Picture-in-Picture stays anchored across tab switches and background transitions.
struct VoiceCallPiPSourceHost: UIViewRepresentable {
    @ObservedObject var callSession: VoiceCallSession
    let registry: LiveKitVideoTrackRegistry?
    let onRestoreCallSheet: () -> Void

    func makeCoordinator() -> VoiceCallPiPController {
        VoiceCallPiPController()
    }

    func makeUIView(context: Context) -> UIView {
        let view = UIView(frame: CGRect(x: 0, y: 0, width: 1, height: 1))
        view.isUserInteractionEnabled = false
        view.backgroundColor = .clear
        context.coordinator.attach(
            sourceView: view,
            callSession: callSession,
            onRestoreCallSheet: onRestoreCallSheet
        )
        return view
    }

    func updateUIView(_ uiView: UIView, context: Context) {
        context.coordinator.attach(
            sourceView: uiView,
            callSession: callSession,
            onRestoreCallSheet: onRestoreCallSheet
        )
        context.coordinator.update(callSession: callSession, registry: registry)
    }

    static func dismantleUIView(_ uiView: UIView, coordinator: VoiceCallPiPController) {
        coordinator.stopIfActive()
    }
}
