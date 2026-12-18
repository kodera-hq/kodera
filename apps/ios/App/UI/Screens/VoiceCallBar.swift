import SwiftUI
import KoderaClient

/// Persistent 56 pt bar anchored at the bottom of `SignedInView` while a voice call is active.
///
/// Survives channel switches, tab switches, and backgrounding. Displays channel name, live status
/// or active speaker indicator, quick Mute toggle, Audio Route action, and Leave control.
struct VoiceCallBar: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    @ObservedObject var callSession: VoiceCallSession
    let onExpand: () -> Void
    let onOpenRoutePicker: () -> Void

    static var minimumHeight: CGFloat {
        KoderaTokens.Mobile.HitTarget.minimum + KoderaTokens.Space.s3
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let channelName = callSession.target?.channelName ?? ""

        VStack(spacing: 0) {
            Rectangle()
                .fill(palette.railLine)
                .frame(height: 1)
                .accessibilityHidden(true)

            HStack(spacing: KoderaTokens.Space.s2) {
                Button(action: onExpand) {
                    HStack(spacing: KoderaTokens.Space.s2) {
                        statusIndicator(palette: palette)

                        VStack(alignment: .leading, spacing: KoderaTokens.Space.s1 / 2) {
                            Text(verbatim: channelName)
                                .koderaTextStyle(.author)
                                .foregroundStyle(palette.onInverse)
                                .lineLimit(dynamicTypeSize.isAccessibilitySize ? 2 : 1)
                                .multilineTextAlignment(.leading)

                            Text(verbatim: statusLine)
                                .koderaTextStyle(.caption)
                                .foregroundStyle(statusColor(palette: palette))
                                .lineLimit(1)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .frame(minHeight: KoderaTokens.Mobile.HitTarget.minimum)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityElement(children: .combine)
                .accessibilityAddTraits(.isButton)
                .accessibilityLabel(Text(verbatim: "\(channelName), \(statusLine)"))
                .accessibilityHint(Text("voice.bar_expand_hint"))

                HStack(spacing: KoderaTokens.Space.s1) {
                    roundControl(
                        icon: callSession.isMuted ? .micOff : .mic,
                        accessibilityKey: callSession.isMuted ? "voice.action_unmute" : "voice.action_mute",
                        background: callSession.isMuted ? palette.onInverse : palette.inverse2,
                        foreground: callSession.isMuted ? palette.inverse : palette.onInverse,
                        isEnabled: !callSession.isListenOnly && callSession.phase != .held
                    ) {
                        Task { await callSession.toggleMute() }
                    }

                    roundControl(
                        icon: routeIcon,
                        accessibilityKey: "voice.action_audio_output",
                        background: palette.inverse2,
                        foreground: palette.onInverse,
                        isEnabled: true,
                        action: onOpenRoutePicker
                    )

                    roundControl(
                        icon: .phoneEnd,
                        accessibilityKey: "voice.action_leave",
                        background: palette.bad,
                        foreground: palette.onInverse,
                        isEnabled: true
                    ) {
                        Task { await callSession.leave() }
                    }
                }
            }
            .padding(.horizontal, KoderaTokens.Space.s3)
            .padding(.vertical, KoderaTokens.Space.s1)
            .frame(minHeight: Self.minimumHeight)
        }
        .background(palette.inverse)
    }

    @ViewBuilder
    private func statusIndicator(palette: KoderaTokens.Palette) -> some View {
        let dotSize = KoderaTokens.Space.s2
        switch callSession.phase {
        case .connected:
            Circle()
                .fill(palette.okOnDark)
                .frame(width: dotSize, height: dotSize)
                .accessibilityHidden(true)
        case .joining, .reconnecting:
            Circle()
                .stroke(palette.okOnDark, lineWidth: 2)
                .frame(width: dotSize, height: dotSize)
                .accessibilityHidden(true)
        case .held:
            Circle()
                .fill(palette.warn)
                .frame(width: dotSize, height: dotSize)
                .accessibilityHidden(true)
        case .idle, .ended:
            EmptyView()
        }
    }

    private func roundControl(
        icon: KIconName,
        accessibilityKey: LocalizedStringKey,
        background: Color,
        foreground: Color,
        isEnabled: Bool,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            KIcon(icon, size: .md)
                .foregroundStyle(foreground)
                .frame(width: KoderaTokens.Mobile.HitTarget.minimum, height: KoderaTokens.Mobile.HitTarget.minimum)
                .background(background, in: Circle())
        }
        .buttonStyle(.plain)
        .disabled(!isEnabled)
        .opacity(isEnabled ? 1 : 0.45)
        .accessibilityLabel(Text(accessibilityKey))
    }

    private var routeIcon: KIconName {
        switch callSession.audioRoute {
        case .speaker, .earpiece: .speaker
        case .bluetooth, .wiredHeadset: .headphones
        }
    }

    private var statusLine: String {
        if let speaker = callSession.activeSpeakerNames.first, callSession.phase == .connected {
            return "\(speaker) · \(Self.formatDuration(callSession.elapsedSeconds))"
        }
        switch callSession.phase {
        case .joining:
            return NSLocalizedString("voice.status_joining", comment: "")
        case .connected:
            if callSession.isListenOnly {
                return NSLocalizedString("voice.status_listen_only", comment: "")
            }
            return String.localizedStringWithFormat(
                NSLocalizedString("voice.status_connected_duration", comment: ""),
                Self.formatDuration(callSession.elapsedSeconds)
            )
        case .reconnecting:
            return NSLocalizedString("voice.status_reconnecting", comment: "")
        case .held:
            return NSLocalizedString("voice.status_held", comment: "")
        case .idle, .ended:
            return NSLocalizedString("voice.status_ended", comment: "")
        }
    }

    private func statusColor(palette: KoderaTokens.Palette) -> Color {
        switch callSession.phase {
        case .connected: palette.okOnDark
        case .joining, .reconnecting: palette.onInverseDim
        case .held: palette.warn
        case .idle, .ended: palette.onInverseDim
        }
    }

    static func formatDuration(_ totalSeconds: Int) -> String {
        let clamped = max(0, totalSeconds)
        let hours = clamped / 3600
        let minutes = (clamped % 3600) / 60
        let seconds = clamped % 60
        if hours > 0 {
            return String(format: "%d:%02d:%02d", hours, minutes, seconds)
        }
        return String(format: "%02d:%02d", minutes, seconds)
    }
}
