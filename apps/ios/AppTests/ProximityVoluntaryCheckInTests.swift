import Foundation
import SwiftUI
import XCTest
import KoderaClient
import KoderaDomain
@testable import Kodera

@MainActor
private final class HostedTestGattDriver: ProximityGattRadioDriver {
    var onPeerTokenObserved: (@MainActor (Data, Int) -> Void)?
    private(set) var startedTokens: [Data] = []
    private(set) var stopCount = 0

    func startAdvertisingAndScanning(ephemeralToken: Data) throws {
        startedTokens.append(ephemeralToken)
    }

    func stopAll() {
        stopCount += 1
    }
}

@MainActor
private final class HostedTestBonjourDriver: ProximityBonjourLanDriver {
    var onPeerTxtObserved: (@MainActor ([String: String]) -> Void)?
    private(set) var startedTxtRecords: [[String: String]] = []
    private(set) var stopCount = 0

    func startAdvertisingAndBrowsing(txtRecord: [String: String], quicPort: UInt16) throws {
        startedTxtRecords.append(txtRecord)
    }

    func stopAll() {
        stopCount += 1
    }
}

@MainActor
final class ProximityVoluntaryCheckInTests: XCTestCase {
    private let orgId = "11111111-1111-4111-8111-111111111111"
    private let masterKey = Data((0..<32).map { UInt8($0 + 1) })
    private let localSeed = Data((0..<32).map { UInt8($0 + 65) })
    private let peerSeed = Data((0..<32).map { UInt8($0 + 129) })

    func testVoluntaryPresentationKeysResolveLocalizedStringsInAppBundle() {
        let allKeys: [String] = [
            "proximity.voluntary_title",
            "proximity.voluntary_pledge",
            "proximity.voluntary_duration_label",
            ProximityVoluntaryPresentation.durationKey(for: .minutes15),
            ProximityVoluntaryPresentation.durationKey(for: .minutes30),
            ProximityVoluntaryPresentation.durationKey(for: .hour1),
            ProximityVoluntaryPresentation.durationKey(for: .hours2),
            "proximity.voluntary_note_label",
            "proximity.voluntary_note_placeholder",
            "proximity.voluntary_note_audience",
            "proximity.voluntary_workspace_pending",
            "proximity.voluntary_leave",
            ProximityVoluntaryPresentation.badgeKey(isSessionActive: true),
            ProximityVoluntaryPresentation.badgeKey(isSessionActive: false),
            "proximity.voluntary_peers_heading",
            "proximity.voluntary_peers_empty",
            ProximityVoluntaryPresentation.distanceBandKey(for: .immediate),
            ProximityVoluntaryPresentation.distanceBandKey(for: .near),
            ProximityVoluntaryPresentation.distanceBandKey(for: .ambient),
            "proximity.voluntary_lan_badge",
            "proximity.voluntary_checked_in_badge",
            "proximity.voluntary_open_thread",
            "proximity.voluntary_activate",
            "proximity.voluntary_activate_hint",
            "proximity.voluntary_leave_hint",
            "proximity.voluntary_live_active",
        ]

        for key in allKeys {
            let localized = NSLocalizedString(key, comment: "")
            XCTAssertFalse(localized.isEmpty)
            XCTAssertNotEqual(localized, key, "Missing localization in bundle for \(key)")
        }
    }

    func testOpenThreadLabelUsesAroundMeNameInEnglishAndFrench() throws {
        let key = "proximity.voluntary_open_thread"
        for (language, expected) in [("en", "Open Around Me"), ("fr", "Ouvrir À proximité")] {
            let path = try XCTUnwrap(Bundle.main.path(forResource: language, ofType: "lproj"), language)
            let bundle = try XCTUnwrap(Bundle(path: path))
            let label = bundle.localizedString(forKey: key, value: nil, table: nil)
            XCTAssertEqual(label, expected, language)
            XCTAssertFalse(label.contains("#proximity"), language)
            XCTAssertFalse(label.contains("#urgence"), language)
        }
    }

    func testVoluntaryCheckInViewBindsSessionLifecycleAndPeerCallbacks() throws {
        let gatt = HostedTestGattDriver()
        let bonjour = HostedTestBonjourDriver()
        let session = VoluntaryProximityRadioSession(gattDriver: gatt, bonjourDriver: bonjour)

        try session.provision(
            organisationId: orgId,
            scopeTag: "paris-hub",
            workspaceMasterKey: masterKey,
            deviceSeed: localSeed
        )
        try session.grantForegroundConsent()
        session.selectedDuration = .hour1
        session.statusNote = "Salle B · café"
        try session.startVoluntarySession(nowUnixSeconds: 1_760_000_000)

        XCTAssertTrue(session.isSessionActive)
        XCTAssertEqual(gatt.startedTokens.count, 1)
        XCTAssertEqual(bonjour.startedTxtRecords.count, 1)

        let peerToken = try EphemeralHkdfTokenCodec.mint(
            organisationId: orgId,
            scopeTag: "paris-hub",
            workspaceMasterKey: masterKey,
            deviceSeed: peerSeed,
            nowUnixSeconds: 1_760_000_005,
            counter: 1
        )
        let peer = try session.ingestBleObservation(
            tokenData: peerToken.raw,
            rssiDbm: -48,
            peerNote: "Stand café",
            nowUnixSeconds: 1_760_000_005
        )
        XCTAssertEqual(peer.distanceBand, .immediate)

        var opened = 0
        let view = ProximityVoluntaryCheckInView(session: session, onOpenProximity: { opened += 1 })
        view.onOpenProximity?()
        XCTAssertEqual(opened, 1)
        XCTAssertNil(ProximityVoluntaryCheckInView(session: session).onOpenProximity)

        let gattStopsBeforeLeave = gatt.stopCount
        let bonjourStopsBeforeLeave = bonjour.stopCount
        session.leaveProximity()
        XCTAssertFalse(session.isSessionActive)
        XCTAssertTrue(session.peers.isEmpty)
        XCTAssertEqual(gatt.stopCount, gattStopsBeforeLeave + 1)
        XCTAssertEqual(bonjour.stopCount, bonjourStopsBeforeLeave + 1)
    }

    /// Only "Same network" remains as a transport badge (p0-copy R1): the distance badge covers a Bluetooth
    /// reading, and a peer relayed by the workspace carries no extra badge.
    func testOnlyTheSameNetworkBadgeRemainsBesideTheDistanceBadge() {
        func peer(rssi: Int?, lan: Bool) -> DiscoveredProximityPeer {
            DiscoveredProximityPeer(id: "0123456789abcdef", handle: "prox-01234567", statusNote: "",
                                    distanceBand: .near, viaBonjourLan: lan, rssiDbm: rssi,
                                    observedAtUnixSeconds: 1_760_000_000)
        }
        XCTAssertNil(ProximityVoluntaryPresentation.sameNetworkKey(for: peer(rssi: -60, lan: false)))
        XCTAssertEqual(ProximityVoluntaryPresentation.sameNetworkKey(for: peer(rssi: nil, lan: true)),
                       "proximity.voluntary_lan_badge")
        XCTAssertEqual(ProximityVoluntaryPresentation.sameNetworkKey(for: peer(rssi: -60, lan: true)),
                       "proximity.voluntary_lan_badge")
        XCTAssertNil(ProximityVoluntaryPresentation.sameNetworkKey(for: peer(rssi: nil, lan: false)))
        XCTAssertEqual(ProximityVoluntaryPresentation.distanceBadgeKey(for: peer(rssi: -60, lan: false)),
                       "proximity.voluntary_band_near")
        XCTAssertEqual(ProximityVoluntaryPresentation.distanceBadgeKey(for: peer(rssi: nil, lan: true)),
                       "proximity.voluntary_checked_in_badge")
        XCTAssertEqual(ProximityVoluntaryPresentation.distanceBadgeKey(for: peer(rssi: nil, lan: false)),
                       "proximity.voluntary_checked_in_badge")
        // The live badge shows only while the member is visible; there is no "Ready" badge.
        XCTAssertEqual(ProximityVoluntaryPresentation.liveBadgeKey(isSessionActive: true), "proximity.voluntary_live_active")
        XCTAssertNil(ProximityVoluntaryPresentation.liveBadgeKey(isSessionActive: false))
    }

    func testRadarPulseRunsOnlyForAnActiveSessionWithoutReducedMotion() {
        XCTAssertNotNil(ProximityVoluntaryPresentation.pulsePeriod(isSessionActive: true, reduceMotion: false))
        XCTAssertNil(ProximityVoluntaryPresentation.pulsePeriod(isSessionActive: true, reduceMotion: true))
        XCTAssertNil(ProximityVoluntaryPresentation.pulsePeriod(isSessionActive: false, reduceMotion: false))
        XCTAssertNil(ProximityVoluntaryPresentation.pulsePeriod(isSessionActive: false, reduceMotion: true))
        XCTAssertGreaterThan(ProximityVoluntaryPresentation.pulsePeriod(isSessionActive: true, reduceMotion: false) ?? 0, 0)
    }

    func testOneTapActivationPrefersHostActivationThenPreparationAndLeaveRoutesToKillSwitch() throws {
        let session = VoluntaryProximityRadioSession(gattDriver: HostedTestGattDriver(),
                                                     bonjourDriver: HostedTestBonjourDriver())
        var activations = 0
        var preparations = 0
        var leaves = 0

        ProximityVoluntaryCheckInView(session: session, onPrepare: { preparations += 1 },
                                      onActivate: { activations += 1 }).activatePresence()
        XCTAssertEqual(activations, 1)
        XCTAssertEqual(preparations, 0)

        ProximityVoluntaryCheckInView(session: session, onPrepare: { preparations += 1 }).activatePresence()
        XCTAssertEqual(preparations, 1)

        ProximityVoluntaryCheckInView(session: session, onLeave: { leaves += 1 }).leavePresence()
        XCTAssertEqual(leaves, 1)
        XCTAssertFalse(session.isSessionActive)
    }

    func testOneTapActivationWithoutHostCallbacksGrantsConsentAndStartsProvisionedSession() throws {
        let gatt = HostedTestGattDriver()
        let bonjour = HostedTestBonjourDriver()
        let session = VoluntaryProximityRadioSession(gattDriver: gatt, bonjourDriver: bonjour)
        let unprovisioned = ProximityVoluntaryCheckInView(session: session)
        XCTAssertFalse(unprovisioned.canActivate, "Nothing to start before provisioning or a host preparation")
        XCTAssertTrue(ProximityVoluntaryCheckInView(session: session, canPrepare: true).canActivate)
        XCTAssertFalse(ProximityVoluntaryCheckInView(session: session, isPreparing: true, canPrepare: true).canActivate)

        try session.provision(
            organisationId: orgId,
            scopeTag: "paris-hub",
            workspaceMasterKey: masterKey,
            deviceSeed: localSeed
        )
        let view = ProximityVoluntaryCheckInView(session: session, statusNoteIsShared: true)
        XCTAssertTrue(view.canActivate)
        XCTAssertFalse(session.hasForegroundConsent)

        view.activatePresence()
        XCTAssertTrue(session.hasForegroundConsent)
        XCTAssertTrue(session.isSessionActive)
        XCTAssertEqual(gatt.startedTokens.count, 1)
        XCTAssertEqual(bonjour.startedTxtRecords.count, 1)

        view.leavePresence()
        XCTAssertFalse(session.isSessionActive)
        XCTAssertTrue(session.peers.isEmpty)
    }

    func testProximityQuickCardSubtitleFollowsSessionAndPeers() {
        XCTAssertEqual(ProximityQuickCard.subtitleKey(isSessionActive: false, peerCount: 3), "workspace.proximity_card_idle")
        XCTAssertEqual(ProximityQuickCard.subtitleKey(isSessionActive: true, peerCount: 0), "workspace.proximity_card_active")
        XCTAssertEqual(ProximityQuickCard.subtitleKey(isSessionActive: true, peerCount: 2), "workspace.proximity_card_peers")
        for key in ["workspace.proximity_card_idle", "workspace.proximity_card_active", "workspace.proximity_card_peers",
                    "workspace.proximity_card_title", "workspace.proximity_card_hint", "workspace.tab_channels",
                    "workspace.tab_proximity", "workspace.tab_profile", "workspace.refresh"] {
            XCTAssertNotEqual(NSLocalizedString(key, comment: ""), key, "Missing localization in bundle for \(key)")
        }
    }
}

// The legacy controller still has contract witnesses; its removed card has no production presentation.
enum ProximitySurfacePresentation {
    static func localRadioStatusKey(for status: LocalBLERadioStatus) -> String {
        switch status {
        case .unprovisioned:
            "proximity.ble_status_unprovisioned"
        case .awaitingForegroundConsent:
            "proximity.ble_status_awaiting_consent"
        case .suspendedInBackground:
            "proximity.ble_status_suspended_background"
        case .throttled(.batteryBudgetExceeded):
            "proximity.ble_status_battery_paused"
        case .throttled:
            "proximity.ble_status_duty_throttled"
        case .scanningWindowActive:
            "proximity.ble_status_scanning"
        case .readyForLocalRadio:
            "proximity.ble_status_ready"
        }
    }

    static func onlineRelayStatusKey(for status: OnlineMatrixRelayStatus) -> String {
        switch status {
        case .disconnected:
            "proximity.online_disconnected"
        case .connectedRoom:
            "proximity.online_connected"
        }
    }
}
