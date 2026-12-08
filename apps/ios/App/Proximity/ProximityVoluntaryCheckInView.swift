import SwiftUI
import KoderaClient
import KoderaDomain

enum ProximityVoluntaryPresentation {
    /// How a peer reached this device. A peer can be heard over several at once.
    enum Transport: Equatable, CaseIterable {
        case bluetooth
        case localNetwork
        case workspace
    }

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

    /// The short live status beside the radar: "Active" while the beacon runs, "Ready" otherwise.
    static func liveBadgeKey(isSessionActive: Bool) -> String {
        isSessionActive ? "proximity.voluntary_live_active" : "proximity.voluntary_live_ready"
    }

    /// A Bluetooth reading carries an RSSI, a local-network sighting is flagged, and a peer with
    /// neither was relayed by the workspace broker.
    static func transports(for peer: DiscoveredProximityPeer) -> [Transport] {
        var transports: [Transport] = []
        if peer.rssiDbm != nil { transports.append(.bluetooth) }
        if peer.viaBonjourLan { transports.append(.localNetwork) }
        return transports.isEmpty ? [.workspace] : transports
    }

    static func transportKey(for transport: Transport) -> String {
        switch transport {
        case .bluetooth: "proximity.voluntary_ble_badge"
        case .localNetwork: "proximity.voluntary_lan_badge"
        case .workspace: "proximity.voluntary_workspace_badge"
        }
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
    var onOpenEphemeralThread: ((DiscoveredProximityPeer) -> Void)?
    var onStartDirectCall: ((DiscoveredProximityPeer) -> Void)?
    var textChannelLabel: String? = nil
    var audioChannelLabel: String? = nil
    /// A host that keeps this view in a tab clears provisioning itself when the whole shell goes away:
    /// switching tabs is not leaving.
    var clearsProvisioningOnDisappear = true

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.scenePhase) private var scenePhase

    private var palette: KoderaTokens.Palette {
        KoderaTokens.activePalette(for: colorScheme)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s5) {
            radarHeader
            privacyPledgeBanner
            durationSelector
            if statusNoteIsShared { statusNoteField }
            sessionControls
            statusMessages
            peerRadarList
        }
        .foregroundStyle(palette.ink)
        .padding(KoderaTokens.Space.s5)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg))
        .overlay(
            RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg)
                .strokeBorder(palette.borderSoft)
        )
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
            HStack(alignment: .center, spacing: KoderaTokens.Space.s3) {
                Label("proximity.voluntary_title", systemImage: "dot.radiowaves.left.and.right")
                    .font(NativeTypography.heading)
                    .accessibilityAddTraits(.isHeader)
                Spacer(minLength: KoderaTokens.Space.s2)
                if session.isSessionActive || canActivate {
                    liveBadge
                }
            }
            ProximityRadarBeacon(isActive: session.isSessionActive, peerCount: session.peers.count, palette: palette)
                .frame(maxWidth: .infinity)
            Text(LocalizedStringKey(ProximityVoluntaryPresentation.badgeKey(isSessionActive: session.isSessionActive)))
                .font(NativeTypography.caption)
                .foregroundStyle(palette.ink2)
                .frame(maxWidth: .infinity)
        }
    }

    private var liveBadge: some View {
        let active = session.isSessionActive
        return HStack(spacing: KoderaTokens.Space.s1) {
            Circle()
                .fill(active ? palette.ok : palette.ink3)
                .frame(width: KoderaTokens.Space.s2, height: KoderaTokens.Space.s2)
                .accessibilityHidden(true)
            Text(LocalizedStringKey(ProximityVoluntaryPresentation.liveBadgeKey(isSessionActive: active)))
                .font(NativeTypography.caption)
        }
        .foregroundStyle(active ? palette.okInk : palette.ink2)
        .padding(.horizontal, KoderaTokens.Space.s3)
        .padding(.vertical, KoderaTokens.Space.s1)
        .background(active ? palette.okSoft : palette.muted, in: Capsule())
        .overlay(Capsule().strokeBorder(active ? palette.okBorder : palette.borderSoft))
        .accessibilityElement(children: .combine)
    }

    private var privacyPledgeBanner: some View {
        Label("proximity.voluntary_pledge", systemImage: "lock.shield")
            .font(NativeTypography.caption)
            .foregroundStyle(palette.ink2)
            .fixedSize(horizontal: false, vertical: true)
            .padding(KoderaTokens.Space.s3)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(palette.sunken, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
            .overlay(
                RoundedRectangle(cornerRadius: KoderaTokens.Radius.md)
                    .strokeBorder(palette.borderSoft)
            )
    }

    // MARK: Settings

    private var durationSelector: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            Text("proximity.voluntary_duration_label")
                .font(NativeTypography.caption)
                .foregroundStyle(palette.ink3)
            HStack(spacing: KoderaTokens.Space.s2) {
                ForEach(ProximitySessionDuration.allCases, id: \.rawValue) { preset in
                    let isSelected = session.selectedDuration == preset
                    Button {
                        session.selectedDuration = preset
                    } label: {
                        Text(LocalizedStringKey(ProximityVoluntaryPresentation.durationKey(for: preset)))
                            .font(NativeTypography.monoCaption)
                            .foregroundStyle(isSelected ? palette.onInverse : palette.ink2)
                            .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s10)
                            .background(isSelected ? palette.action : palette.sunken, in: Capsule())
                            .overlay(Capsule().strokeBorder(isSelected ? palette.action : palette.borderSoft))
                            .contentShape(Capsule())
                    }
                    .buttonStyle(.plain)
                    .disabled(session.isSessionActive)
                    .accessibilityAddTraits(isSelected ? .isSelected : [])
                }
            }
        }
    }

    private var statusNoteField: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            Text("proximity.voluntary_note_label")
                .font(NativeTypography.caption)
                .foregroundStyle(palette.ink3)
            TextField(
                LocalizedStringKey("proximity.voluntary_note_placeholder"),
                text: $session.statusNote
            )
            .font(NativeTypography.body)
            .padding(KoderaTokens.Space.s3)
            .background(palette.sunken, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
            .overlay(
                RoundedRectangle(cornerRadius: KoderaTokens.Radius.md)
                    .strokeBorder(palette.borderInput)
            )
            .disabled(session.isSessionActive)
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
            Button(role: .destructive, action: leavePresence) {
                Label("proximity.voluntary_leave", systemImage: "xmark.circle")
                    .font(NativeTypography.emphasis)
                    .foregroundStyle(palette.badInk)
                    .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.bordered)
            .accessibilityHint(Text("proximity.voluntary_leave_hint"))
        } else {
            Button(action: activatePresence) {
                HStack(spacing: KoderaTokens.Space.s2) {
                    if isPreparing {
                        ProgressView().tint(palette.onInverse).accessibilityHidden(true)
                    } else {
                        Image(systemName: "antenna.radiowaves.left.and.right").accessibilityHidden(true)
                    }
                    Text("proximity.voluntary_activate")
                }
                .font(NativeTypography.emphasis)
                .foregroundStyle(palette.onInverse)
                .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
                .contentShape(Rectangle())
            }
            .buttonStyle(.borderedProminent)
            .disabled(!canActivate)
            .accessibilityHint(Text("proximity.voluntary_activate_hint"))
        }
    }

    @ViewBuilder
    private var statusMessages: some View {
        if isPreparing {
            Text("proximity.voluntary_preparing")
                .font(NativeTypography.caption)
                .foregroundStyle(palette.ink2)
        }
        if let preparationErrorKey {
            Label(LocalizedStringKey(preparationErrorKey), systemImage: "exclamationmark.triangle")
                .font(NativeTypography.caption)
                .foregroundStyle(palette.warnInk)
                .fixedSize(horizontal: false, vertical: true)
        }
        if !session.isSessionActive && !isPreparing && !canActivate && session.isForegroundActive {
            Text("proximity.voluntary_workspace_pending")
                .font(NativeTypography.caption)
                .foregroundStyle(palette.ink3)
                .fixedSize(horizontal: false, vertical: true)
        }
        if session.lastError != nil {
            Label("proximity.voluntary_unavailable", systemImage: "exclamationmark.triangle")
                .font(NativeTypography.caption)
                .foregroundStyle(palette.warnInk)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    // MARK: Peers

    private var peerRadarList: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            HStack {
                Text("proximity.voluntary_peers_heading")
                    .font(NativeTypography.emphasis)
                    .accessibilityAddTraits(.isHeader)
                Spacer(minLength: KoderaTokens.Space.s2)
                if !session.peers.isEmpty {
                    Text(verbatim: "\(session.peers.count)")
                        .font(NativeTypography.monoCaption)
                        .foregroundStyle(palette.accentInk)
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
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            HStack(alignment: .top, spacing: KoderaTokens.Space.s3) {
                Text(verbatim: String(peer.handle.prefix(1)).uppercased())
                    .font(NativeTypography.emphasis)
                    .foregroundStyle(palette.accentInk)
                    .frame(width: KoderaTokens.Space.s10, height: KoderaTokens.Space.s10)
                    .background(palette.accentSoft, in: Circle())
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                    Text(verbatim: peer.handle)
                        .font(NativeTypography.monoBody)
                        .lineLimit(1)
                    if !peer.statusNote.isEmpty {
                        Text(verbatim: peer.statusNote)
                            .font(NativeTypography.caption)
                            .foregroundStyle(palette.ink2)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    peerBadges(peer)
                }
                Spacer(minLength: 0)
            }
            .accessibilityElement(children: .combine)
            HStack(spacing: KoderaTokens.Space.s2) {
                Button {
                    onOpenEphemeralThread?(peer)
                } label: {
                    HStack(spacing: KoderaTokens.Space.s1) {
                        Image(systemName: "bubble.left.and.bubble.right")
                        if let textChannelLabel {
                            Text(verbatim: textChannelLabel)
                        } else {
                            Text("proximity.voluntary_open_thread")
                        }
                    }
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.accentInk)
                    .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s10)
                }
                .buttonStyle(.bordered)
                .disabled(onOpenEphemeralThread == nil)

                Button {
                    onStartDirectCall?(peer)
                } label: {
                    HStack(spacing: KoderaTokens.Space.s1) {
                        Image(systemName: "phone")
                        if let audioChannelLabel {
                            Text(verbatim: audioChannelLabel)
                        } else {
                            Text("proximity.voluntary_start_call")
                        }
                    }
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.accentInk)
                    .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s10)
                }
                .buttonStyle(.bordered)
                .disabled(onStartDirectCall == nil)
            }
        }
        .padding(KoderaTokens.Space.s3)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(palette.sunken, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
        .overlay(
            RoundedRectangle(cornerRadius: KoderaTokens.Radius.md)
                .strokeBorder(palette.borderSoft)
        )
    }

    private func peerBadges(_ peer: DiscoveredProximityPeer) -> some View {
        HStack(spacing: KoderaTokens.Space.s1) {
            pill(ProximityVoluntaryPresentation.distanceBadgeKey(for: peer),
                 foreground: palette.accentInk, background: palette.accentSoft)
            ForEach(ProximityVoluntaryPresentation.transports(for: peer), id: \.self) { transport in
                pill(ProximityVoluntaryPresentation.transportKey(for: transport),
                     foreground: palette.tag1Fg, background: palette.tag1Bg, monospaced: true)
            }
        }
    }

    private func pill(_ key: String, foreground: Color, background: Color, monospaced: Bool = false) -> some View {
        Text(LocalizedStringKey(key))
            .font(monospaced ? NativeTypography.monoCaption : NativeTypography.caption)
            .foregroundStyle(foreground)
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
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private static let ringCount = 3
    private var outerDiameter: CGFloat { KoderaTokens.Space.s12 * 3 }
    private var coreDiameter: CGFloat { KoderaTokens.Space.s12 + KoderaTokens.Space.s2 }

    var body: some View {
        let period = ProximityVoluntaryPresentation.pulsePeriod(isSessionActive: isActive, reduceMotion: reduceMotion)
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
