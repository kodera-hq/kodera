import AVKit
import SwiftUI
import KoderaClient
import KoderaMedia

/// Full voice & video channel sheet.
///
/// Displays adaptive video stage (grid, spotlight, receive-only screen share pinch-to-zoom),
/// live call state, participants with active speaker rings, audio output route picker,
/// camera controls (hidden when listen-only), mute toggle, and leave.
struct VoiceCallSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.displayScale) private var displayScale
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    @ObservedObject var callSession: VoiceCallSession
    let videoTrackRegistry: LiveKitVideoTrackRegistry?
    let channelName: String

    init(
        callSession: VoiceCallSession,
        videoTrackRegistry: LiveKitVideoTrackRegistry? = nil,
        channelName: String? = nil
    ) {
        self.callSession = callSession
        self.videoTrackRegistry = videoTrackRegistry
        self.channelName = channelName ?? callSession.target?.channelName ?? ""
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        KSheetContainer(
            title: resolvedTitle,
            subtitle: statusSubtitle,
            onDismiss: { dismiss() }
        ) {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
                if let failure = callSession.errorBanner {
                    errorBanner(for: failure)
                }

                if let videoProblem = callSession.videoProblem {
                    KBanner(
                        Text(LocalizedStringKey(Self.videoProblemKey(for: videoProblem))),
                        tone: .warn,
                        actionLabel: Text("kit.sheet.close"),
                        announcesOnAppear: true,
                        onAction: callSession.dismissVideoProblem
                    )
                }

                if callSession.isListenOnly && callSession.isActive {
                    KBanner(Text("voice.listen_only_notice"), tone: .info)
                }

                if callSession.isActive && !callSession.videoFeeds.isEmpty {
                    VideoStageView(
                        callSession: callSession,
                        videoTrackRegistry: videoTrackRegistry
                    )
                }

                participantsSection(palette: palette)

                if callSession.isActive {
                    audioRouteSection(palette: palette)
                    activeControlsSection(palette: palette)
                } else {
                    inactiveControlsSection
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private var resolvedTitle: String {
        let activeName = callSession.target?.channelName ?? ""
        return activeName.isEmpty ? channelName : activeName
    }

    private var statusSubtitle: String {
        switch callSession.phase {
        case .joining:
            return NSLocalizedString("voice.status_joining", comment: "")
        case .connected:
            if callSession.isListenOnly {
                return NSLocalizedString("voice.status_listen_only", comment: "")
            }
            return String.localizedStringWithFormat(
                NSLocalizedString("voice.status_connected_duration", comment: ""),
                VoiceCallBar.formatDuration(callSession.elapsedSeconds)
            )
        case .reconnecting:
            return NSLocalizedString("voice.status_reconnecting", comment: "")
        case .held:
            return NSLocalizedString("voice.status_held", comment: "")
        case .idle, .ended:
            return NSLocalizedString("voice.status_ended", comment: "")
        }
    }

    @ViewBuilder
    private func errorBanner(for failure: VoiceCallFailure) -> some View {
        let key = Self.errorKey(for: failure)
        if failure.isRetryableByReconnect && !callSession.isActive {
            KBanner(
                Text(LocalizedStringKey(key)),
                tone: .warn,
                actionLabel: Text("session.retry"),
                isActionEnabled: true,
                announcesOnAppear: true
            ) {
                Task { await callSession.retry() }
            }
        } else {
            KBanner(Text(LocalizedStringKey(key)), tone: .warn, announcesOnAppear: true)
        }
    }

    @ViewBuilder
    private func participantsSection(palette: KoderaTokens.Palette) -> some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            Text(verbatim: String.localizedStringWithFormat(
                NSLocalizedString("voice.participants_header", comment: ""),
                callSession.participants.count
            ))
            .koderaTextStyle(.caption)
            .foregroundStyle(palette.ink3)

            if callSession.participants.isEmpty {
                KCard {
                    Text("voice.participants_empty")
                        .koderaTextStyle(.body)
                        .foregroundStyle(palette.ink3)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
            } else {
                KCard {
                    VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                        ForEach(callSession.participants) { participant in
                            participantRow(participant, palette: palette)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
        }
    }

    private func participantRow(_ participant: VoiceParticipant, palette: KoderaTokens.Palette) -> some View {
        let speaking = participant.isSpeaking || callSession.activeSpeakerIds.contains(participant.id)
        let label = participant.isLocal
            ? "\(participant.displayName) (\(NSLocalizedString("voice.participant_you", comment: "")))"
            : participant.displayName

        return HStack(spacing: KoderaTokens.Space.s3) {
            KAvatar(name: participant.displayName, identity: participant.id, size: .md)
                .overlay {
                    if speaking {
                        Circle()
                            .stroke(palette.ok, lineWidth: 2)
                            .padding(-2)
                            .accessibilityHidden(true)
                    }
                }

            VStack(alignment: .leading, spacing: KoderaTokens.Space.s1 / 2) {
                Text(verbatim: label)
                    .koderaTextStyle(.bodyCompact)
                    .foregroundStyle(palette.ink)
                    .fixedSize(horizontal: false, vertical: true)

                if speaking {
                    Text("voice.participant_speaking")
                        .koderaTextStyle(.caption)
                        .foregroundStyle(palette.okInk)
                } else if participant.isMuted {
                    Text("voice.participant_muted")
                        .koderaTextStyle(.caption)
                        .foregroundStyle(palette.ink3)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)

            if participant.isMuted {
                KIcon(.micOff, size: .sm, accessibilityLabel: "voice.participant_muted")
                    .foregroundStyle(palette.ink3)
            }
        }
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder
    private func audioRouteSection(palette: KoderaTokens.Palette) -> some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            HStack {
                Text("voice.action_audio_output")
                    .koderaTextStyle(.caption)
                    .foregroundStyle(palette.ink3)
                Spacer(minLength: 0)
                SystemAudioRoutePickerButton(tintColor: UIColor(palette.ink2))
                    .frame(width: KoderaTokens.Mobile.HitTarget.minimum, height: KoderaTokens.Mobile.HitTarget.minimum)
                    .accessibilityLabel(Text("voice.action_audio_output"))
            }

            KCard {
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                    ForEach(callSession.availableRoutes, id: \.self) { route in
                        let selected = callSession.audioRoute == route
                        Button {
                            callSession.selectAudioRoute(route)
                        } label: {
                            HStack(spacing: KoderaTokens.Space.s3) {
                                KIcon(route.isExternalDevice ? .headphones : .speaker, size: .md)
                                    .foregroundStyle(selected ? palette.accentInk : palette.ink3)
                                Text(verbatim: Self.routeLabel(for: route))
                                    .koderaTextStyle(.bodyCompact)
                                    .foregroundStyle(palette.ink)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                if selected {
                                    KIcon(.check, size: .sm)
                                        .foregroundStyle(palette.accentInk)
                                }
                            }
                            .kHitTarget()
                        }
                        .buttonStyle(.plain)
                        .accessibilityAddTraits(selected ? [.isButton, .isSelected] : .isButton)
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func activeControlsSection(palette: KoderaTokens.Palette) -> some View {
        let isHeld = callSession.phase == .held
        let canUseCamera = !callSession.isListenOnly && callSession.phase == .connected
        let cameraOnOrStarting = callSession.cameraState != .off

        VStack(spacing: KoderaTokens.Space.s3) {
            if !callSession.isListenOnly {
                HStack(spacing: KoderaTokens.Space.s2) {
                    cameraControlButton(
                        titleKey: cameraOnOrStarting ? "voice.action_camera_off" : "voice.action_camera_on",
                        systemImage: cameraOnOrStarting ? "video.fill" : "video.slash",
                        isActive: cameraOnOrStarting,
                        isLoading: callSession.cameraState == .starting,
                        isEnabled: canUseCamera || cameraOnOrStarting,
                        palette: palette
                    ) {
                        Task { await callSession.toggleCamera() }
                    }

                    if callSession.cameraState == .on {
                        cameraFlipButton(
                            isEnabled: !callSession.isFlippingCamera,
                            palette: palette
                        ) {
                            Task { await callSession.flipCamera() }
                        }
                    }
                }
            }

            KButton(
                callSession.isMuted ? Text("voice.action_unmute") : Text("voice.action_mute"),
                variant: callSession.isMuted ? .primary : .secondary,
                leadingIcon: callSession.isMuted ? .micOff : .mic,
                isEnabled: !callSession.isListenOnly && !isHeld,
                fullWidth: true
            ) {
                Task { await callSession.toggleMute() }
            }

            KButton(
                Text("voice.action_leave"),
                variant: .destructive,
                leadingIcon: .phoneEnd,
                fullWidth: true
            ) {
                Task {
                    await callSession.leave()
                    dismiss()
                }
            }
        }
    }

    private func cameraControlButton(
        titleKey: LocalizedStringKey,
        systemImage: String,
        isActive: Bool,
        isLoading: Bool,
        isEnabled: Bool,
        palette: KoderaTokens.Palette,
        action: @escaping () -> Void
    ) -> some View {
        let colors = KButtonColors.resolve(
            variant: isActive ? .primary : .secondary,
            isEnabled: isEnabled,
            palette: palette
        )
        let shape = RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous)

        return Button(action: action) {
            ZStack {
                HStack(spacing: KoderaTokens.Space.s2) {
                    Image(systemName: systemImage)
                        .resizable()
                        .aspectRatio(contentMode: .fit)
                        .frame(width: KoderaTokens.Mobile.Icon.md, height: KoderaTokens.Mobile.Icon.md)
                        .accessibilityHidden(true)
                    Text(titleKey)
                        .multilineTextAlignment(.center)
                }
                .opacity(isLoading ? 0 : 1)

                if isLoading {
                    ProgressView()
                        .tint(colors.foreground)
                        .accessibilityHidden(true)
                }
            }
            .koderaTextStyle(.headline)
            .foregroundStyle(colors.foreground)
            .padding(.horizontal, KoderaTokens.Space.s4)
            .padding(.vertical, KoderaTokens.Space.s1)
            .frame(maxWidth: .infinity, minHeight: KoderaTokens.Mobile.Row.member)
            .background(colors.background, in: shape)
            .overlay {
                if let border = colors.border {
                    shape.strokeBorder(border, lineWidth: kodera.metrics.hairline(displayScale: displayScale))
                }
            }
        }
        .buttonStyle(.plain)
        // Keep tappable while `.starting` (isActive == true) so the user can cancel an in-flight camera start.
        .disabled(!isEnabled)
        .accessibilityLabel(Text(titleKey))
    }

    private func cameraFlipButton(
        isEnabled: Bool,
        palette: KoderaTokens.Palette,
        action: @escaping () -> Void
    ) -> some View {
        let colors = KButtonColors.resolve(variant: .secondary, isEnabled: isEnabled, palette: palette)
        let shape = RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous)

        return Button(action: action) {
            Image(systemName: "arrow.triangle.2.circlepath.camera")
                .resizable()
                .aspectRatio(contentMode: .fit)
                .frame(width: KoderaTokens.Mobile.Icon.md, height: KoderaTokens.Mobile.Icon.md)
                .foregroundStyle(colors.foreground)
                .frame(minWidth: KoderaTokens.Mobile.Row.member, minHeight: KoderaTokens.Mobile.Row.member)
                .background(colors.background, in: shape)
                .overlay {
                    if let border = colors.border {
                        shape.strokeBorder(border, lineWidth: kodera.metrics.hairline(displayScale: displayScale))
                    }
                }
        }
        .buttonStyle(.plain)
        .disabled(!isEnabled)
        .accessibilityLabel(Text("voice.action_camera_flip"))
    }

    @ViewBuilder
    private var inactiveControlsSection: some View {
        VStack(spacing: KoderaTokens.Space.s3) {
            if let target = callSession.target, !target.isConfidential {
                KButton(Text("voice.action_join"), variant: .primary, leadingIcon: .speaker, fullWidth: true) {
                    Task { await callSession.retry() }
                }
            }
            KButton(Text("kit.sheet.close"), variant: .secondary, fullWidth: true) {
                dismiss()
            }
        }
    }

    static func routeLabel(for route: VoiceAudioRoute) -> String {
        switch route {
        case .speaker:
            return NSLocalizedString("voice.route_speaker", comment: "")
        case .earpiece:
            return NSLocalizedString("voice.route_earpiece", comment: "")
        case let .bluetooth(name):
            return name ?? NSLocalizedString("voice.route_bluetooth", comment: "")
        case let .wiredHeadset(name):
            return name ?? NSLocalizedString("voice.route_wired", comment: "")
        }
    }

    static func errorKey(for failure: VoiceCallFailure) -> String {
        switch failure {
        case .confidentialVoiceUnavailable: "voice.error_confidential"
        case .unauthenticated: "voice.error_unauthenticated"
        case .forbidden: "voice.error_forbidden"
        case .rateLimited: "voice.error_rate_limited"
        case .unavailable, .malformed: "voice.error_unavailable"
        case .network, .connectionLost: "voice.error_connection_lost"
        case .removed: "voice.error_removed"
        case .roomClosed: "voice.error_closed"
        case .elsewhere: "voice.error_elsewhere"
        case .microphoneDenied: "voice.error_microphone_denied"
        }
    }

    static func videoProblemKey(for problem: VoiceVideoProblem) -> String {
        switch problem {
        case .cameraDenied: "voice.error_camera_denied"
        case .cameraUnavailable: "voice.error_camera_unavailable"
        case .cameraInUse: "voice.error_camera_in_use"
        }
    }
}

/// Native iOS `AVRoutePickerView` wrapper for Bluetooth / AirPlay / Speaker selection.
private struct SystemAudioRoutePickerButton: UIViewRepresentable {
    let tintColor: UIColor

    func makeUIView(context: Context) -> AVRoutePickerView {
        let picker = AVRoutePickerView()
        picker.prioritizesVideoDevices = false
        picker.tintColor = tintColor
        picker.activeTintColor = tintColor
        return picker
    }

    func updateUIView(_ uiView: AVRoutePickerView, context: Context) {
        uiView.tintColor = tintColor
        uiView.activeTintColor = tintColor
    }
}
