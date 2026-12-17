import Foundation
import XCTest
@testable import KoderaClient

@MainActor
private final class FakeVoiceMediaEngine: VoiceMediaEngine {
    var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?

    struct ConnectCall: Equatable {
        let url: URL
        let token: String
        let listenOnly: Bool
        let startMuted: Bool
        let startHeld: Bool
    }

    var connectCalls: [ConnectCall] = []
    var micCalls: [Bool] = []
    var pauseCalls: [Bool] = []
    var disconnectHandles: [UUID?] = []
    var disconnectCount: Int { disconnectHandles.count }
    var connectError: (any Error)?
    var micError: (any Error)?
    var pauseError: (any Error)?
    var activeHandle: UUID?

    @discardableResult
    func connect(url: URL, token: String, listenOnly: Bool, startMuted: Bool, startHeld: Bool) async throws -> UUID {
        connectCalls.append(ConnectCall(url: url, token: token, listenOnly: listenOnly, startMuted: startMuted, startHeld: startHeld))
        if let connectError { throw connectError }
        let handle = UUID()
        activeHandle = handle
        let local = VoiceParticipant(id: "@me:community.kodera.example", displayName: "me", isLocal: true, isMuted: startMuted)
        onEvent?(.connected(participants: [local], localMuted: startMuted))
        return handle
    }

    func setMicrophoneEnabled(_ enabled: Bool) async throws {
        micCalls.append(enabled)
        if let micError { throw micError }
        onEvent?(.localMuteChanged(!enabled))
    }

    func setAudioPaused(_ paused: Bool) async throws {
        pauseCalls.append(paused)
        if paused, let pauseError { throw pauseError }
    }

    func disconnect(handle: UUID?) async {
        if let handle, activeHandle != handle { return }
        activeHandle = nil
        disconnectHandles.append(handle)
    }
}

@MainActor
private final class FakeVoiceSystemBridge: VoiceCallSystemBridge {
    var onAction: (@MainActor (VoiceSystemCallAction) -> Void)?
    var currentRoute: VoiceAudioRoute = .speaker
    var availableRoutes: [VoiceAudioRoute] = [.speaker, .earpiece]

    var outgoingStarts: [(UUID, String, String)] = []
    var connectingUUIDs: [UUID] = []
    var connectedUUIDs: [UUID] = []
    var mutedReports: [(UUID, Bool)] = []
    var heldReports: [(UUID, Bool)] = []
    var endedReports: [(UUID, VoiceSystemEndReason)] = []
    var defaultRouteApplications = 0
    var preferredRoutesApplied: [VoiceAudioRoute] = []

    func startOutgoingCall(callUUID: UUID, channelId: String, channelName: String) async throws {
        outgoingStarts.append((callUUID, channelId, channelName))
    }

    func reportConnecting(callUUID: UUID) {
        connectingUUIDs.append(callUUID)
    }

    func reportConnected(callUUID: UUID) {
        connectedUUIDs.append(callUUID)
    }

    func reportMuted(callUUID: UUID, muted: Bool) {
        mutedReports.append((callUUID, muted))
    }

    func reportHeld(callUUID: UUID, held: Bool) {
        heldReports.append((callUUID, held))
    }

    func reportEnded(callUUID: UUID, reason: VoiceSystemEndReason) {
        endedReports.append((callUUID, reason))
    }

    func applyPreferredRoute(_ route: VoiceAudioRoute) {
        preferredRoutesApplied.append(route)
        currentRoute = route
    }

    func applyDefaultVoiceRoute() {
        defaultRouteApplications += 1
    }
}

final class VoiceCallSessionTests: XCTestCase {
    private let ordinaryTarget = VoiceCallTarget(
        organisationId: "11111111-1111-4111-8111-111111111111",
        channelId: "22222222-2222-4222-8222-222222222222",
        channelName: "office-hours",
        roomId: "!voice:community.kodera.example",
        isConfidential: false
    )

    private let confidentialTarget = VoiceCallTarget(
        organisationId: "11111111-1111-4111-8111-111111111111",
        channelId: "33333333-3333-4333-8333-333333333333",
        channelName: "board-secret",
        roomId: "!secret:community.kodera.example",
        isConfidential: true
    )

    @MainActor
    func testJoinConnectsOutgoingCallAppliesDefaultRouteAndTogglesMute() async {
        let engine = FakeVoiceMediaEngine()
        let bridge = FakeVoiceSystemBridge()
        var tokenCount = 0

        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                tokenCount += 1
                return RoomGrant(
                    url: URL(string: "wss://community.kodera.example/")!,
                    token: "jwt-\(tokenCount)",
                    listenOnly: false
                )
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )

        await session.join(ordinaryTarget)

        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.target, ordinaryTarget)
        XCTAssertFalse(session.isMuted)
        XCTAssertFalse(session.isListenOnly)
        XCTAssertEqual(bridge.outgoingStarts.count, 1)
        XCTAssertEqual(bridge.outgoingStarts.first?.1, ordinaryTarget.channelId)
        XCTAssertEqual(bridge.outgoingStarts.first?.2, ordinaryTarget.channelName)
        XCTAssertEqual(bridge.connectingUUIDs.count, 1)
        XCTAssertEqual(bridge.connectedUUIDs.count, 1)
        XCTAssertEqual(bridge.defaultRouteApplications, 1)
        XCTAssertEqual(engine.connectCalls.count, 1)
        XCTAssertEqual(engine.connectCalls.first?.token, "jwt-1")

        await session.toggleMute()
        XCTAssertTrue(session.isMuted)
        XCTAssertEqual(engine.micCalls, [false])

        await session.toggleMute()
        XCTAssertFalse(session.isMuted)
        XCTAssertEqual(engine.micCalls, [false, true])

        await session.leave()
        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(engine.disconnectCount, 1)
        XCTAssertEqual(bridge.endedReports.last?.1, .localEnded)
    }

    @MainActor
    func testConfidentialChannelRefusesFailClosedWithoutTokenRequest() async {
        let engine = FakeVoiceMediaEngine()
        let bridge = FakeVoiceSystemBridge()
        var grantCalled = false

        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                grantCalled = true
                return RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "never", listenOnly: false)
            }
        )

        await session.join(confidentialTarget)

        XCTAssertFalse(grantCalled)
        XCTAssertEqual(session.phase, .idle)
        XCTAssertEqual(session.errorBanner, .confidentialVoiceUnavailable)
        XCTAssertTrue(engine.connectCalls.isEmpty)
        XCTAssertTrue(bridge.outgoingStarts.isEmpty)
    }

    @MainActor
    func testServerE2eeRequiredRefusesFailClosedWithoutConnectingMedia() async {
        let engine = FakeVoiceMediaEngine()
        let bridge = FakeVoiceSystemBridge()

        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                throw .confidentialVoiceUnavailable
            }
        )

        await session.join(ordinaryTarget)

        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.errorBanner, .confidentialVoiceUnavailable)
        XCTAssertTrue(engine.connectCalls.isEmpty)
        XCTAssertTrue(bridge.outgoingStarts.isEmpty)
    }

    @MainActor
    func testListenOnlyGrantSkipsMicAndBlocksUnmute() async {
        let engine = FakeVoiceMediaEngine()
        let bridge = FakeVoiceSystemBridge()

        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-listen", listenOnly: true)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )

        await session.join(ordinaryTarget)
        XCTAssertTrue(session.isListenOnly)
        XCTAssertTrue(session.isMuted)
        XCTAssertEqual(engine.connectCalls.first?.listenOnly, true)
        XCTAssertEqual(engine.connectCalls.first?.startMuted, true)

        await session.setMuted(false)
        XCTAssertTrue(session.isMuted)
        XCTAssertTrue(engine.micCalls.isEmpty)

        await session.leave()
    }

    @MainActor
    func testGsmInterruptionHoldsWithoutDisconnectingAndResumesCleanly() async {
        let engine = FakeVoiceMediaEngine()
        let bridge = FakeVoiceSystemBridge()

        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-hold", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )

        await session.join(ordinaryTarget)
        XCTAssertEqual(session.phase, .connected)

        // Incoming GSM call / CallKit hold
        bridge.onAction?(.audioInterruptionBegan)
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertEqual(session.phase, .held)
        XCTAssertEqual(engine.disconnectCount, 0)
        XCTAssertEqual(engine.pauseCalls, [true])

        // GSM call ends with shouldResume
        bridge.onAction?(.audioInterruptionEnded(shouldResume: true))
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(engine.pauseCalls, [true, false])
        XCTAssertEqual(engine.disconnectCount, 0)

        await session.leave()
    }

    @MainActor
    func testBoundedReconnectFetchesFreshTokenAndStopsOnAuthError() async {
        let engine = FakeVoiceMediaEngine()
        let bridge = FakeVoiceSystemBridge()
        var tokensIssued = 0

        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                tokensIssued += 1
                if tokensIssued == 1 {
                    return RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-initial", listenOnly: false)
                }
                return RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-rejoin-\(tokensIssued)", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 5_000_000) },
            randomUnit: { 0.0 }
        )

        await session.join(ordinaryTarget)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(engine.connectCalls.map(\.token), ["jwt-initial"])

        // Simulate transient connection loss -> should fetch a brand-new JWT and reconnect
        engine.onEvent?(.disconnected(.connectionLost))
        try? await Task.sleep(nanoseconds: 60_000_000)

        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(engine.connectCalls.map(\.token), ["jwt-initial", "jwt-rejoin-2"])

        // Simulate participant removed -> MUST NOT reconnect
        engine.onEvent?(.disconnected(.removed))
        try? await Task.sleep(nanoseconds: 40_000_000)
        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.errorBanner, .removed)
        XCTAssertEqual(engine.connectCalls.count, 2)
    }

    @MainActor
    func testReconnectStopsCleanlyOn401Or403() async {
        let engine = FakeVoiceMediaEngine()
        let bridge = FakeVoiceSystemBridge()
        var calls = 0

        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                calls += 1
                if calls == 1 {
                    return RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-1", listenOnly: false)
                }
                throw .forbidden
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 5_000_000) },
            randomUnit: { 0.0 }
        )

        await session.join(ordinaryTarget)
        engine.onEvent?(.disconnected(.connectionLost))
        try? await Task.sleep(nanoseconds: 60_000_000)

        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.errorBanner, .forbidden)
        XCTAssertEqual(calls, 2)
    }

    func testAudioRouteResolverDefaultsToSpeakerUnlessHeadsetOrBluetoothConnected() {
        // Phone with only speaker/earpiece -> speakerphone default (R7)
        XCTAssertEqual(
            VoiceAudioRouteResolver.defaultRoute(
                outputs: [VoiceAudioPortDescriptor(kind: .earpiece, name: "Receiver")],
                availableInputs: []
            ),
            .speaker
        )

        // Connected Bluetooth HFP -> Bluetooth wins over speaker
        XCTAssertEqual(
            VoiceAudioRouteResolver.defaultRoute(
                outputs: [VoiceAudioPortDescriptor(kind: .bluetoothHFP, name: "AirPods Pro")],
                availableInputs: []
            ),
            .bluetooth(name: "AirPods Pro")
        )

        // Connected Bluetooth LE input -> Bluetooth wins
        XCTAssertEqual(
            VoiceAudioRouteResolver.defaultRoute(
                outputs: [VoiceAudioPortDescriptor(kind: .earpiece, name: "Receiver")],
                availableInputs: [VoiceAudioPortDescriptor(kind: .bluetoothLE, name: "Hearing Aid")]
            ),
            .bluetooth(name: "Hearing Aid")
        )

        // Wired headphones -> wired headset wins
        XCTAssertEqual(
            VoiceAudioRouteResolver.defaultRoute(
                outputs: [VoiceAudioPortDescriptor(kind: .headphones, name: "Headphones")],
                availableInputs: []
            ),
            .wiredHeadset(name: "Headphones")
        )
    }

    func testParticipantIdentityParsingAndReconnectBackoff() {
        XCTAssertEqual(
            VoiceParticipant.matrixUserId(fromIdentity: "@alice:community.kodera.example|DEV01"),
            "@alice:community.kodera.example"
        )
        XCTAssertEqual(VoiceParticipant.fallbackDisplayName(forUserId: "@alice:community.kodera.example"), "alice")
        XCTAssertNil(VoiceParticipant.matrixUserId(fromIdentity: "not-a-matrix-id"))

        XCTAssertEqual(VoiceCallSession.reconnectDelayMilliseconds(attempt: 0, randomUnit: 1.0), 1_000)
        XCTAssertEqual(VoiceCallSession.reconnectDelayMilliseconds(attempt: 1, randomUnit: 1.0), 2_000)
        XCTAssertEqual(VoiceCallSession.reconnectDelayMilliseconds(attempt: 4, randomUnit: 1.0), 16_000)
        XCTAssertEqual(VoiceCallSession.reconnectDelayMilliseconds(attempt: 6, randomUnit: 1.0), 30_000)
        XCTAssertEqual(VoiceCallSession.reconnectDelayMilliseconds(attempt: 0, randomUnit: 0.0), 500)
    }

    @MainActor
    func testGsmHoldDuringJoinAndAcrossReconnectNeverLeaksAudio() async {
        final class GatedEngine: VoiceMediaEngine {
            var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?
            var connectContinuation: CheckedContinuation<Void, Never>?
            var pauseCalls: [Bool] = []
            var micCalls: [Bool] = []
            var connectStartMuted: [Bool] = []

            func connect(url: URL, token: String, listenOnly: Bool, startMuted: Bool, startHeld: Bool) async throws -> UUID {
                connectStartMuted.append(startMuted)
                await withCheckedContinuation { cont in
                    connectContinuation = cont
                }
                let local = VoiceParticipant(id: "@me:community.kodera.example", displayName: "me", isLocal: true, isMuted: startMuted)
                onEvent?(.connected(participants: [local], localMuted: startMuted))
                return UUID()
            }

            func setMicrophoneEnabled(_ enabled: Bool) async throws {
                micCalls.append(enabled)
                onEvent?(.localMuteChanged(!enabled))
            }

            func setAudioPaused(_ paused: Bool) async throws {
                pauseCalls.append(paused)
            }

            func disconnect(handle: UUID?) async {}
        }

        let engine = GatedEngine()
        let bridge = FakeVoiceSystemBridge()
        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-held-join", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )

        let joinTask = Task { @MainActor in
            await session.join(ordinaryTarget)
        }
        while engine.connectContinuation == nil {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }

        // GSM interruption arrives while still joining.
        bridge.onAction?(.audioInterruptionBegan)
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertEqual(session.phase, .held)
        XCTAssertTrue(session.isMuted)

        // Initial connect finishes while held -> must remain held and paused, never unmute (enforces mic=false).
        engine.connectContinuation?.resume()
        await joinTask.value
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertEqual(session.phase, .held)
        XCTAssertTrue(session.isMuted)
        XCTAssertEqual(engine.pauseCalls.last, true)
        XCTAssertFalse(engine.micCalls.contains(true))

        // SDK reconnect while held -> must remain held and paused, still never enabling mic.
        engine.onEvent?(.reconnecting)
        XCTAssertEqual(session.phase, .held)
        engine.onEvent?(.reconnected)
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertEqual(session.phase, .held)
        XCTAssertEqual(engine.pauseCalls.last, true)
        XCTAssertFalse(engine.micCalls.contains(true))

        // Unhold resumes audio and microphone.
        bridge.onAction?(.audioInterruptionEnded(shouldResume: true))
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertFalse(session.isMuted)
        XCTAssertEqual(engine.pauseCalls.last, false)
        XCTAssertEqual(engine.micCalls.last, true)

        await session.leave()
    }

    @MainActor
    func testMicrophoneCaptureFailureReflectsMutedStateAndErrorBanner() async {
        let engine = FakeVoiceMediaEngine()
        let bridge = FakeVoiceSystemBridge()
        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-mic-fail", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )

        await session.join(ordinaryTarget)
        XCTAssertEqual(session.phase, .connected)

        engine.onEvent?(.microphoneCaptureFailed)
        XCTAssertTrue(session.isMuted)
        XCTAssertEqual(session.errorBanner, .microphoneDenied)

        await session.leave()
    }

    @MainActor
    func testDelayedTeardownFromPreviousCallNeverClobbersNewerCall() async {
        final class SlowDisconnectEngine: VoiceMediaEngine {
            var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?
            var disconnectContinuation: CheckedContinuation<Void, Never>?
            var shouldGateNextDisconnect = false
            var activeHandle: UUID?
            var disconnectedHandles: [UUID?] = []

            func connect(url: URL, token: String, listenOnly: Bool, startMuted: Bool, startHeld: Bool) async throws -> UUID {
                let handle = UUID()
                activeHandle = handle
                let local = VoiceParticipant(id: "@me:community.kodera.example", displayName: "me", isLocal: true, isMuted: startMuted)
                onEvent?(.connected(participants: [local], localMuted: startMuted))
                return handle
            }

            func setMicrophoneEnabled(_ enabled: Bool) async throws {}
            func setAudioPaused(_ paused: Bool) async throws {}

            func disconnect(handle: UUID?) async {
                if shouldGateNextDisconnect {
                    shouldGateNextDisconnect = false
                    await withCheckedContinuation { cont in
                        disconnectContinuation = cont
                    }
                }
                if let handle, activeHandle != handle {
                    return
                }
                activeHandle = nil
                disconnectedHandles.append(handle)
            }
        }

        let engine = SlowDisconnectEngine()
        let bridge = FakeVoiceSystemBridge()
        let secondTarget = VoiceCallTarget(
            organisationId: ordinaryTarget.organisationId,
            channelId: "44444444-4444-4444-8444-444444444444",
            channelName: "design-sync",
            roomId: "!design:community.kodera.example",
            isConfidential: false
        )
        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-handle-bound", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )

        await session.join(ordinaryTarget)
        XCTAssertEqual(session.phase, .connected)
        let handleA = engine.activeHandle

        // Start a slow account-boundary teardown for call A, then immediately join call B.
        engine.shouldGateNextDisconnect = true
        let boundaryTask = Task { @MainActor in
            await session.disconnectForAccountBoundary()
        }
        while engine.disconnectContinuation == nil {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }

        await session.join(secondTarget)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.target?.channelId, secondTarget.channelId)
        let handleB = engine.activeHandle
        XCTAssertNotEqual(handleA, handleB)

        // Complete the stale disconnect from call A -> call B must stay connected, handleB active, target intact!
        engine.disconnectContinuation?.resume()
        await boundaryTask.value
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.target?.channelId, secondTarget.channelId)
        XCTAssertEqual(engine.activeHandle, handleB)

        await session.leave()
    }

    @MainActor
    func testMuteDuringJoiningAndReconnectingPreventsFalseUnmute() async {
        final class DelayedConnectEngine: VoiceMediaEngine {
            var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?
            var connectContinuation: CheckedContinuation<Void, Never>?
            var micCalls: [Bool] = []

            func connect(url: URL, token: String, listenOnly: Bool, startMuted: Bool, startHeld: Bool) async throws -> UUID {
                await withCheckedContinuation { cont in
                    connectContinuation = cont
                }
                // Deliberately emit localMuted: false to verify VoiceCallSession never overrides preferredMuted.
                let local = VoiceParticipant(id: "@me:community.kodera.example", displayName: "me", isLocal: true, isMuted: false)
                onEvent?(.connected(participants: [local], localMuted: false))
                return UUID()
            }

            func setMicrophoneEnabled(_ enabled: Bool) async throws {
                micCalls.append(enabled)
            }

            func setAudioPaused(_ paused: Bool) async throws {}
            func disconnect(handle: UUID?) async {}
        }

        let engine = DelayedConnectEngine()
        let bridge = FakeVoiceSystemBridge()
        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-mute-race", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )

        let joinTask = Task { @MainActor in
            await session.join(ordinaryTarget)
        }
        while engine.connectContinuation == nil {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }

        // User taps mute while still joining.
        await session.setMuted(true)
        XCTAssertTrue(session.isMuted)
        XCTAssertEqual(engine.micCalls, [false])

        engine.connectContinuation?.resume()
        await joinTask.value
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertTrue(session.isMuted)
        XCTAssertTrue(engine.micCalls.allSatisfy { $0 == false })

        // User unmutes, enters reconnecting, then mutes while reconnecting -> must stay muted after reconnected!
        await session.setMuted(false)
        engine.onEvent?(.reconnecting)
        XCTAssertEqual(session.phase, .reconnecting)
        await session.setMuted(true)
        XCTAssertEqual(engine.micCalls.last, false)
        engine.onEvent?(.reconnected)
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertTrue(session.isMuted)
        XCTAssertEqual(engine.micCalls.last, false)

        await session.leave()
    }

    @MainActor
    func testMicrophoneDisableFailureFailsClosedByDisconnecting() async {
        let engine = FakeVoiceMediaEngine()
        let bridge = FakeVoiceSystemBridge()
        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-mute-fail", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )

        await session.join(ordinaryTarget)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertFalse(session.isMuted)

        engine.micError = VoiceCallFailure.microphoneDenied
        await session.setMuted(true)

        // Fail-closed: cannot confirm capture stopped -> must disconnect rather than falsely show muted.
        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.errorBanner, .microphoneDenied)
        XCTAssertEqual(engine.disconnectCount, 1)
    }

    @MainActor
    func testReconnectWhileHeldPreservesStartHeldAndAudioSessionDeactivateRespectsHold() async {
        let engine = FakeVoiceMediaEngine()
        let bridge = FakeVoiceSystemBridge()
        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-held-reconnect", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 5_000_000) },
            randomUnit: { 0.0 }
        )

        await session.join(ordinaryTarget)
        XCTAssertEqual(session.phase, .connected)

        // Enter explicit GSM hold.
        bridge.onAction?(.setHeld(true))
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertEqual(session.phase, .held)

        // Connection drops while held -> reconnect must pass startHeld: true and stay held!
        engine.onEvent?(.disconnected(.connectionLost))
        try? await Task.sleep(nanoseconds: 60_000_000)
        XCTAssertEqual(engine.connectCalls.count, 2)
        XCTAssertEqual(engine.connectCalls.last?.startHeld, true)
        XCTAssertEqual(session.phase, .held)

        // Audio session reactivation while held must NOT unpause audio or exit hold!
        bridge.onAction?(.audioSessionDeactivated)
        bridge.onAction?(.audioSessionActivated)
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertEqual(session.phase, .held)
        XCTAssertEqual(engine.pauseCalls.last, true)

        // Explicit unhold resumes audio cleanly.
        bridge.onAction?(.setHeld(false))
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(engine.pauseCalls.last, false)

        // When NOT held, audioSessionDeactivated pauses and audioSessionActivated resumes.
        bridge.onAction?(.audioSessionDeactivated)
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(engine.pauseCalls.last, true)

        bridge.onAction?(.audioSessionActivated)
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(engine.pauseCalls.last, false)

        await session.leave()
    }

    @MainActor
    func testSystemOriginatedMuteAndHoldEmitZeroEchoTransactionsToCallKit() async {
        let engine = FakeVoiceMediaEngine()
        let bridge = FakeVoiceSystemBridge()
        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-no-echo", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )

        await session.join(ordinaryTarget)
        bridge.mutedReports.removeAll()
        bridge.heldReports.removeAll()

        // System-originated CallKit hold & unhold must emit 0 echo transactions back to CallKit.
        bridge.onAction?(.setHeld(true))
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertTrue(bridge.heldReports.isEmpty)

        bridge.onAction?(.setHeld(false))
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertTrue(bridge.heldReports.isEmpty)

        // System-originated CallKit mute (when engine does not echo back a contradictory change) emits 0 mute echoes.
        final class QuietMicEngine: VoiceMediaEngine {
            var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?
            func connect(url: URL, token: String, listenOnly: Bool, startMuted: Bool, startHeld: Bool) async throws -> UUID { UUID() }
            func setMicrophoneEnabled(_ enabled: Bool) async throws {}
            func setAudioPaused(_ paused: Bool) async throws {}
            func disconnect(handle: UUID?) async {}
        }
        let quietEngine = QuietMicEngine()
        let quietBridge = FakeVoiceSystemBridge()
        let quietSession = VoiceCallSession(
            engine: quietEngine,
            systemBridge: quietBridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-quiet", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )
        await quietSession.join(ordinaryTarget)
        quietBridge.mutedReports.removeAll()
        quietBridge.onAction?(.setMuted(true))
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertTrue(quietSession.isMuted)
        XCTAssertTrue(quietBridge.mutedReports.isEmpty)

        await session.leave()
        await quietSession.leave()
    }

    @MainActor
    func testLeaveAndConfidentialityCutoffDuringInFlightReconnectDisconnectImmediatelyWithoutEnablingMic() async {
        final class ReconnectGatedEngine: VoiceMediaEngine {
            var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?
            var connectCount = 0
            var gateSecondConnect = true
            var reconnectContinuation: CheckedContinuation<Void, Never>?
            var disconnectHandles: [UUID?] = []
            var micCalls: [Bool] = []

            func connect(url: URL, token: String, listenOnly: Bool, startMuted: Bool, startHeld: Bool) async throws -> UUID {
                connectCount += 1
                if connectCount == 2 && gateSecondConnect {
                    await withCheckedContinuation { cont in
                        reconnectContinuation = cont
                    }
                    throw CancellationError()
                }
                let handle = UUID()
                let local = VoiceParticipant(id: "@me:community.kodera.example", displayName: "me", isLocal: true, isMuted: startMuted)
                onEvent?(.connected(participants: [local], localMuted: startMuted))
                return handle
            }

            func setMicrophoneEnabled(_ enabled: Bool) async throws {
                micCalls.append(enabled)
            }
            func setAudioPaused(_ paused: Bool) async throws {}
            func disconnect(handle: UUID?) async {
                disconnectHandles.append(handle)
            }
        }

        // Case A: leave() during in-flight reconnect immediately calls disconnect(handle: nil) before connect resumes.
        let engineA = ReconnectGatedEngine()
        let bridgeA = FakeVoiceSystemBridge()
        let sessionA = VoiceCallSession(
            engine: engineA,
            systemBridge: bridgeA,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-rc-leave", listenOnly: false, roomId: "!voice:community.kodera.example")
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 5_000_000) },
            randomUnit: { 0.0 }
        )
        await sessionA.join(ordinaryTarget)
        engineA.onEvent?(.disconnected(.connectionLost))
        while engineA.reconnectContinuation == nil {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        await sessionA.leave()
        XCTAssertEqual(engineA.disconnectHandles.count, 1)
        XCTAssertNil(engineA.disconnectHandles[0])
        XCTAssertEqual(sessionA.phase, .ended)
        engineA.reconnectContinuation?.resume()
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertFalse(engineA.micCalls.contains(true))
        XCTAssertEqual(sessionA.phase, .ended)

        // Case B: confidentiality cutoff during in-flight reconnect immediately disconnects by roomId before connect resumes.
        let engineB = ReconnectGatedEngine()
        let bridgeB = FakeVoiceSystemBridge()
        let targetWithoutRoom = VoiceCallTarget(
            organisationId: ordinaryTarget.organisationId,
            channelId: ordinaryTarget.channelId,
            channelName: ordinaryTarget.channelName,
            roomId: nil,
            isConfidential: false
        )
        let sessionB = VoiceCallSession(
            engine: engineB,
            systemBridge: bridgeB,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-rc-conf", listenOnly: false, roomId: "!resolved-voice:community.kodera.example")
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 5_000_000) },
            randomUnit: { 0.0 }
        )
        await sessionB.join(targetWithoutRoom)
        XCTAssertEqual(sessionB.target?.roomId, "!resolved-voice:community.kodera.example")
        engineB.onEvent?(.disconnected(.connectionLost))
        while engineB.reconnectContinuation == nil {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        await sessionB.handleChannelSecurityChanged(
            organisationId: "other-org",
            channelId: "other-channel",
            roomId: "!resolved-voice:community.kodera.example",
            isConfidential: true
        )
        XCTAssertEqual(engineB.disconnectHandles.count, 1)
        XCTAssertNil(engineB.disconnectHandles[0])
        XCTAssertEqual(sessionB.phase, .ended)
        XCTAssertEqual(sessionB.errorBanner, .confidentialVoiceUnavailable)
        engineB.reconnectContinuation?.resume()
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertFalse(engineB.micCalls.contains(true))
    }

    @MainActor
    func testStaleUnmuteOrderingBlockedByMicOpVersionAndHoldPauseFailureFailsClosed() async {
        // 1. Stale unmute queued by unhold cannot run after a newer setMuted(true).
        final class GatedResumeEngine: VoiceMediaEngine {
            var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?
            var resumeContinuation: CheckedContinuation<Void, Never>?
            var gateNextUnpause = false
            var micCalls: [Bool] = []

            func connect(url: URL, token: String, listenOnly: Bool, startMuted: Bool, startHeld: Bool) async throws -> UUID {
                let local = VoiceParticipant(id: "@me:community.kodera.example", displayName: "me", isLocal: true, isMuted: startMuted)
                onEvent?(.connected(participants: [local], localMuted: startMuted))
                return UUID()
            }
            func setMicrophoneEnabled(_ enabled: Bool) async throws {
                micCalls.append(enabled)
            }
            func setAudioPaused(_ paused: Bool) async throws {
                if !paused && gateNextUnpause {
                    gateNextUnpause = false
                    await withCheckedContinuation { cont in
                        resumeContinuation = cont
                    }
                }
            }
            func disconnect(handle: UUID?) async {}
        }

        let gatedEngine = GatedResumeEngine()
        let gatedBridge = FakeVoiceSystemBridge()
        let gatedSession = VoiceCallSession(
            engine: gatedEngine,
            systemBridge: gatedBridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-mic-ver", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )
        await gatedSession.join(ordinaryTarget)
        gatedBridge.onAction?(.setHeld(true))
        try? await Task.sleep(nanoseconds: 15_000_000)
        gatedEngine.gateNextUnpause = true
        gatedBridge.onAction?(.setHeld(false))
        while gatedEngine.resumeContinuation == nil {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        // User taps mute BEFORE the unhold async task finishes unpausing.
        await gatedSession.setMuted(true)
        gatedEngine.resumeContinuation?.resume()
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertTrue(gatedSession.isMuted)
        XCTAssertFalse(gatedEngine.micCalls.contains(true))
        await gatedSession.leave()

        // 2. Failed setAudioPaused(true) during hold fails closed by disconnecting.
        let failEngine = FakeVoiceMediaEngine()
        let failBridge = FakeVoiceSystemBridge()
        let failSession = VoiceCallSession(
            engine: failEngine,
            systemBridge: failBridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-pause-fail", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )
        await failSession.join(ordinaryTarget)
        failEngine.pauseError = VoiceCallFailure.microphoneDenied
        failBridge.onAction?(.setHeld(true))
        try? await Task.sleep(nanoseconds: 30_000_000)
        XCTAssertEqual(failSession.phase, .ended)
        XCTAssertEqual(failSession.errorBanner, .microphoneDenied)
        XCTAssertEqual(failEngine.disconnectCount, 1)
    }

    @MainActor
    func testAudioSuspensionDoesNotPushCallKitMuteAndResumesFromPreferredMuted() async {
        let engine = FakeVoiceMediaEngine()
        let bridge = FakeVoiceSystemBridge()
        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-suspend", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )

        await session.join(ordinaryTarget)
        bridge.mutedReports.removeAll()
        engine.micCalls.removeAll()

        // Audio session deactivates and engine reports temporary hardware mute -> must NOT push mute to CallKit.
        bridge.onAction?(.audioSessionDeactivated)
        engine.onEvent?(.localMuteChanged(true))
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertTrue(bridge.mutedReports.isEmpty)

        // Audio session reactivates -> must resume using preferredMuted (false), re-enabling mic!
        bridge.onAction?(.audioSessionActivated)
        try? await Task.sleep(nanoseconds: 20_000_000)
        XCTAssertFalse(session.isMuted)
        XCTAssertEqual(engine.micCalls.last, true)

        await session.leave()
    }
}
