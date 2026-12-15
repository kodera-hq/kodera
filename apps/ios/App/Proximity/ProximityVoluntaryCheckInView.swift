import SwiftUI
import UIKit
import KoderaClient
import KoderaDomain

enum ProximityVoluntaryPresentation {
    static func durationKey(for duration: ProximitySessionDuration) -> String {
        switch duration {
        case .minutes15:
            "proximity.voluntary_duration_15m"
        case .minutes30:
            "proximity.voluntary_duration_30m"
        case .hour1:
            "proximity.voluntary_duration_1h"
        case .hours2:
            "proximity.voluntary_duration_2h"
        }
    }

    static func distanceBandKey(for band: ProximityRadioDistanceBand) -> String {
        switch band {
        case .immediate:
            "proximity.voluntary_band_immediate"
        case .near:
            "proximity.voluntary_band_near"
        case .ambient:
            "proximity.voluntary_band_ambient"
        }
    }

    static func distanceBadgeKey(for peer: DiscoveredProximityPeer) -> String {
        peer.rssiDbm != nil ? distanceBandKey(for: peer.distanceBand) : "proximity.voluntary_checked_in_badge"
    }

    static func badgeKey(isSessionActive: Bool) -> String {
        isSessionActive ? "proximity.voluntary_active_badge" : "proximity.voluntary_inactive_badge"
    }

    /// The short live status beside the radar, shown only while the member is visible.
    static func liveBadgeKey(isSessionActive: Bool) -> String? {
        isSessionActive ? "proximity.voluntary_live_active" : nil
    }

    /// A peer seen on the same local network says so; the distance badge already covers a Bluetooth reading.
    static func sameNetworkKey(for peer: DiscoveredProximityPeer) -> String? {
        peer.viaBonjourLan ? "proximity.voluntary_lan_badge" : nil
    }

    /// The radar ripple period, derived from the motion tokens; `nil` means a still radar.
    static func pulsePeriod(isSessionActive: Bool, reduceMotion: Bool) -> TimeInterval? {
        guard isSessionActive, !reduceMotion else { return nil }
        return KoderaTokens.Motion.gentle.settlingDuration * 4
    }
}

/// Wave 9 voluntary `#proximity` check-in and nearby peer radar view backed by
/// `CoreBluetoothGattRadioDriver` and `NetworkBonjourProximityDriver`.
/// Strictly foreground opt-in, rotating 15-minute HKDF-SHA256 token, zero GPS coordinates,
/// automatic expiry (`<= 2 h`), and one-tap kill-switch (`leaveProximity()`).
@MainActor
struct ProximityVoluntaryCheckInView: View {
    @ObservedObject var session: VoluntaryProximityRadioSession
    var onPrepare: (() -> Void)? = nil
    /// One tap from "off" to a running session (provision, consent, start). Preferred over `onPrepare`.
    var onActivate: (() -> Void)? = nil
    /// The kill-switch. Falls back to `session.leaveProximity()`.
    var onLeave: (() -> Void)? = nil
    var isPreparing = false
    var canPrepare = false
    var preparationErrorKey: String? = nil
    var statusNoteIsShared = false
    var onOpenProximity: (() -> Void)? = nil
    /// A host that keeps this view in a tab clears provisioning itself when the whole shell goes away:
    /// switching tabs is not leaving.
    var clearsProvisioningOnDisappear = true
    /// A deterministic still radar for local visual witnesses; nil follows the system setting.
    var reduceMotionOverride: Bool? = nil

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.kodera) private var kodera
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.postAccessibilityAnnouncement) private var postAnnouncement

    private var stacksAccessibilityLayout: Bool { dynamicTypeSize.isAccessibilitySize }

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    var body: some View {
        let errors = errorKeys
        KCard(contentPadding: KoderaTokens.Space.s5) {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s5) {
                radarHeader
                privacyPledgeBanner
                durationSelector
                if statusNoteIsShared { statusNoteField }
                sessionControls
                statusMessages(errors: errors)
                peerRadarList
                if let onOpenProximity {
                    KButton(Text("proximity.voluntary_open_thread"), variant: .secondary, leadingIcon: .chat,
                            fullWidth: true, action: onOpenProximity)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .foregroundStyle(palette.ink)
        }
        .onChange(of: errors) { [errors] updatedErrors in
            for key in updatedErrors where !errors.contains(key) {
                postAnnouncement(NSAttributedString(
                    string: NSLocalizedString(key, comment: ""),
                    attributes: [.accessibilitySpeechQueueAnnouncement: true]
                ))
            }
        }
        .onAppear {
            session.handleSceneForegroundChange(isActive: scenePhase == .active)
        }
        .onChange(of: scenePhase) { phase in
            session.handleSceneForegroundChange(isActive: phase == .active)
        }
        .onDisappear {
            if clearsProvisioningOnDisappear { session.clearProvisioning() }
        }
    }

    // MARK: Actions

    /// Whether the one-tap activation can run now.
    var canActivate: Bool {
        !isPreparing && session.isForegroundActive
            && (session.organisationId != nil || canPrepare)
    }

    /// One tap: the host's activation when it has one, else its preparation, else the local
    /// consent-then-start sequence of an already provisioned session.
    func activatePresence() {
        if let onActivate { onActivate(); return }
        if let onPrepare { onPrepare(); return }
        if !session.hasForegroundConsent { try? session.grantForegroundConsent() }
        try? session.startVoluntarySession()
    }

    func leavePresence() {
        if let onLeave { onLeave() } else { session.leaveProximity() }
    }

    // MARK: Header

    private var radarHeader: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
            if stacksAccessibilityLayout {
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                    Label("proximity.voluntary_title", systemImage: "dot.radiowaves.left.and.right")
                        .font(NativeTypography.heading)
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityAddTraits(.isHeader)
                    if let key = ProximityVoluntaryPresentation.liveBadgeKey(isSessionActive: session.isSessionActive) {
                        liveBadge(key)
                    }
                }
            } else {
                HStack(alignment: .center, spacing: KoderaTokens.Space.s3) {
                    Label("proximity.voluntary_title", systemImage: "dot.radiowaves.left.and.right")
                        .font(NativeTypography.heading)
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityAddTraits(.isHeader)
                    Spacer(minLength: KoderaTokens.Space.s2)
                    if let key = ProximityVoluntaryPresentation.liveBadgeKey(isSessionActive: session.isSessionActive) {
                        liveBadge(key)
                    }
                }
            }
            ProximityRadarBeacon(isActive: session.isSessionActive, peerCount: session.peers.count, palette: palette,
                                 reduceMotionOverride: reduceMotionOverride)
                .frame(maxWidth: .infinity)
            Text(LocalizedStringKey(ProximityVoluntaryPresentation.badgeKey(isSessionActive: session.isSessionActive)))
                .font(NativeTypography.caption)
                .foregroundStyle(palette.ink2)
                .frame(maxWidth: .infinity)
        }
    }

    private func liveBadge(_ key: String) -> some View {
        HStack(spacing: KoderaTokens.Space.s1) {
            Circle()
                .fill(palette.ok)
                .frame(width: KoderaTokens.Space.s2, height: KoderaTokens.Space.s2)
                .accessibilityHidden(true)
            Text(LocalizedStringKey(key))
                .font(NativeTypography.caption)
        }
        .foregroundStyle(palette.okInk)
        .padding(.horizontal, KoderaTokens.Space.s3)
        .padding(.vertical, KoderaTokens.Space.s1)
        .background(palette.okSoft, in: Capsule())
        .overlay(Capsule().strokeBorder(palette.okBorder))
        .accessibilityElement(children: .combine)
    }

    private var privacyPledgeBanner: some View {
        KBanner(Text("proximity.voluntary_pledge"), icon: .lock, announcesOnAppear: false)
    }

    // MARK: Settings

    private var durationSelector: some View {
        let presets = Array(ProximitySessionDuration.allCases)
        return VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            Text("proximity.voluntary_duration_label")
                .font(NativeTypography.caption)
                .foregroundStyle(palette.ink3)
            if stacksAccessibilityLayout {
                let rows = stride(from: 0, to: presets.count, by: 2).map { index in
                    Array(presets[index..<min(index + 2, presets.count)])
                }
                VStack(spacing: KoderaTokens.Space.s2) {
                    ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                        HStack(spacing: KoderaTokens.Space.s2) {
                            ForEach(row, id: \.rawValue) { preset in
                                durationButton(for: preset)
                            }
                        }
                    }
                }
            } else {
                HStack(spacing: KoderaTokens.Space.s2) {
                    ForEach(presets, id: \.rawValue) { preset in
                        durationButton(for: preset)
                    }
                }
            }
        }
    }

    private func durationButton(for preset: ProximitySessionDuration) -> some View {
        let isSelected = session.selectedDuration == preset
        return Button {
            session.selectedDuration = preset
        } label: {
            Text(LocalizedStringKey(ProximityVoluntaryPresentation.durationKey(for: preset)))
                .font(NativeTypography.monoCaption)
                .foregroundStyle(isSelected ? palette.onInverse : palette.ink2)
                .padding(.horizontal, stacksAccessibilityLayout ? KoderaTokens.Space.s2 : 0)
                .frame(maxWidth: .infinity, minHeight: KoderaTokens.Mobile.HitTarget.minimum)
                .background(isSelected ? palette.action : palette.sunken, in: Capsule())
                .overlay(Capsule().strokeBorder(isSelected ? palette.action : palette.borderSoft))
                .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .disabled(session.isSessionActive)
        .accessibilityAddTraits(isSelected ? .isSelected : [])
    }

    private var statusNoteField: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            KTextField(
                text: $session.statusNote,
                label: Text("proximity.voluntary_note_label"),
                prompt: Text("proximity.voluntary_note_placeholder"),
                isDisabled: session.isSessionActive
            )
            Text("proximity.voluntary_note_audience")
                .font(NativeTypography.caption)
                .foregroundStyle(palette.ink3)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    // MARK: Controls

    @ViewBuilder
    private var sessionControls: some View {
        if session.isSessionActive {
            KButton(Text("proximity.voluntary_leave"), variant: .destructive, leadingIcon: .close,
                    fullWidth: true, action: leavePresence)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityHint(Text("proximity.voluntary_leave_hint"))
        } else {
            KButton(Text("proximity.voluntary_activate"), variant: .primary, leadingIcon: .aroundMe,
                    isLoading: isPreparing, loadingAccessibilityValue: Text("proximity.voluntary_preparing"),
                    isEnabled: canActivate || isPreparing, fullWidth: true, action: activatePresence)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityHint(Text("proximity.voluntary_activate_hint"))
        }
    }

    private var errorKeys: [String] {
        var keys = [preparationErrorKey].compactMap { $0 }
        let unavailable = "proximity.voluntary_unavailable"
        if session.lastError != nil && !keys.contains(unavailable) {
            keys.append(unavailable)
        }
        return keys
    }

    @ViewBuilder
    private func statusMessages(errors: [String]) -> some View {
        if isPreparing {
            KBanner(Text("proximity.voluntary_preparing"), announcesOnAppear: false)
        }
        if !session.isSessionActive && !isPreparing && !canActivate && session.isForegroundActive {
            KBanner(Text("proximity.voluntary_workspace_pending"), announcesOnAppear: false)
        }
        ForEach(errors, id: \.self) { key in
            KBanner(Text(LocalizedStringKey(key)), tone: .warn, announcesOnAppear: false)
        }
    }

    // MARK: Peers

    private var peerRadarList: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            HStack(alignment: stacksAccessibilityLayout ? .top : .center, spacing: KoderaTokens.Space.s2) {
                Text("proximity.voluntary_peers_heading")
                    .font(NativeTypography.emphasis)
                    .fixedSize(horizontal: false, vertical: true)
                    .layoutPriority(1)
                    .accessibilityAddTraits(.isHeader)
                Spacer(minLength: KoderaTokens.Space.s2)
                if !session.peers.isEmpty {
                    Text(verbatim: "\(session.peers.count)")
                        .font(NativeTypography.monoCaption)
                        .foregroundStyle(palette.accentInk)
                        .fixedSize()
                        .padding(.horizontal, KoderaTokens.Space.s2)
                        .padding(.vertical, KoderaTokens.Space.s1)
                        .background(palette.accentSoft, in: Capsule())
                        .accessibilityHidden(true)
                }
            }
            if session.peers.isEmpty {
                Text("proximity.voluntary_peers_empty")
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.ink3)
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                ForEach(session.peers) { peer in
                    peerCard(peer)
                }
            }
        }
    }

    private func peerCard(_ peer: DiscoveredProximityPeer) -> some View {
        HStack(alignment: .top, spacing: KoderaTokens.Space.s3) {
            KAvatar(name: peer.handle, size: .sm, isDecorative: true)
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                Text(verbatim: peer.handle)
                    .font(NativeTypography.monoBody)
                    .fixedSize(horizontal: false, vertical: true)
                if !peer.statusNote.isEmpty {
                    Text(verbatim: peer.statusNote)
                        .font(NativeTypography.caption)
                        .foregroundStyle(palette.ink2)
                        .fixedSize(horizontal: false, vertical: true)
                }
                peerBadges(peer)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .accessibilityElement(children: .combine)
        .padding(KoderaTokens.Space.s3)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(palette.sunken, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
        .overlay(
            RoundedRectangle(cornerRadius: KoderaTokens.Radius.md)
                .strokeBorder(palette.borderSoft)
        )
    }

    private func peerBadges(_ peer: DiscoveredProximityPeer) -> some View {
        let layout = stacksAccessibilityLayout
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: KoderaTokens.Space.s1))
            : AnyLayout(HStackLayout(spacing: KoderaTokens.Space.s1))
        return layout {
            pill(ProximityVoluntaryPresentation.distanceBadgeKey(for: peer),
                 foreground: palette.accentInk, background: palette.accentSoft)
            if let key = ProximityVoluntaryPresentation.sameNetworkKey(for: peer) {
                pill(key, foreground: palette.tag1Fg, background: palette.tag1Bg, monospaced: true)
            }
        }
    }

    private func pill(_ key: String, foreground: Color, background: Color, monospaced: Bool = false) -> some View {
        Text(LocalizedStringKey(key))
            .font(monospaced ? NativeTypography.monoCaption : NativeTypography.caption)
            .foregroundStyle(foreground)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, KoderaTokens.Space.s2)
            .padding(.vertical, KoderaTokens.Space.s1)
            .background(background, in: Capsule())
    }
}

/// Concentric hairline rings around a beacon. While a session runs the rings ripple outward;
/// they stand still when the session is off or the member asked for reduced motion.
private struct ProximityRadarBeacon: View {
    let isActive: Bool
    let peerCount: Int
    let palette: KoderaTokens.Palette
    var reduceMotionOverride: Bool? = nil
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private static let ringCount = 3
    private var outerDiameter: CGFloat { KoderaTokens.Space.s12 * 3 }
    private var coreDiameter: CGFloat { KoderaTokens.Space.s12 + KoderaTokens.Space.s2 }

    var body: some View {
        let period = ProximityVoluntaryPresentation.pulsePeriod(isSessionActive: isActive, reduceMotion: reduceMotionOverride ?? reduceMotion)
        TimelineView(.animation(minimumInterval: nil, paused: period == nil)) { context in
            let phase = period.map { context.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: $0) / $0 }
            ZStack {
                ForEach(0..<Self.ringCount, id: \.self) { ring in
                    rippleRing(ring, phase: phase)
                }
                beacon
            }
            .frame(width: outerDiameter, height: outerDiameter)
        }
        .accessibilityHidden(true)
    }

    @ViewBuilder
    private func rippleRing(_ ring: Int, phase: Double?) -> some View {
        let resting = Double(ring + 1) / Double(Self.ringCount)
        if let phase {
            // Each ring is a third of a period behind the previous one and fades as it widens.
            let progress = (phase + Double(ring) / Double(Self.ringCount)).truncatingRemainder(dividingBy: 1)
            Circle()
                .strokeBorder(palette.accentInk)
                .frame(width: outerDiameter, height: outerDiameter)
                .scaleEffect(0.3 + 0.7 * progress)
                .opacity(1 - progress)
        } else {
            Circle()
                .strokeBorder(ring == Self.ringCount - 1 ? palette.border : palette.borderSoft)
                .background(Circle().fill(ring == 0 ? palette.accentSoft.opacity(isActive ? 1 : 0.4) : .clear))
                .frame(width: outerDiameter, height: outerDiameter)
                .scaleEffect(resting)
        }
    }

    private var beacon: some View {
        ZStack {
            Circle()
                .fill(isActive ? palette.accentSoft : palette.muted)
            Circle()
                .strokeBorder(isActive ? palette.accentInk : palette.border)
            Image(systemName: "dot.radiowaves.left.and.right")
                .font(NativeTypography.heading)
                .foregroundStyle(isActive ? palette.accentInk : palette.ink3)
        }
        .frame(width: coreDiameter, height: coreDiameter)
        .overlay(alignment: .topTrailing) {
            if isActive && peerCount > 0 {
                Text(verbatim: "\(peerCount)")
                    .font(NativeTypography.monoCaption)
                    .foregroundStyle(palette.onInverse)
                    .padding(.horizontal, KoderaTokens.Space.s1 + KoderaTokens.Space.s1 / 2)
                    .background(palette.action, in: Capsule())
            }
        }
    }
}
