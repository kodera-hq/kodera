import SwiftUI
import UIKit
import XCTest
@testable import KoderaClient
@testable import Kodera

final class BlockingStatePresentationTests: XCTestCase {
    private let member = OrganisationChannelsLoader.Member.loaded(name: "Member", organisation: "Workspace")

    static func snapshot(state: WorkspaceState = .initialised, setup: WorkspaceSetupState = .ready) -> WorkspaceSnapshot {
        WorkspaceSnapshot(organisationId: "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f", state: state,
                          setup: WorkspaceSetup(state: setup, reason: nil), canInitialise: false,
                          id: nil, categories: [], uncategorisedChannels: [])
    }

    func testEveryBlockingRowAndSignOut() {
        let rows: [(OrganisationChannelsLoader.Member, OrganisationChannelsLoader.Workspace, BlockingViewState)] = [
            (.unavailable(.coreUnavailable), .hidden, .unavailable),
            (.unavailable(.noOrganisationYet), .hidden, .noWorkspace),
            (member, .loaded(Self.snapshot(state: .notInitialised)), .notReady),
            (member, .loaded(Self.snapshot(setup: .pending)), .notReady),
            (member, .loaded(Self.snapshot(setup: .running)), .notReady),
            (member, .loaded(Self.snapshot(setup: .failed)), .failed),
            (member, .unavailable(.forbidden), .noWorkspace),
            (member, .unavailable(.notFound), .noWorkspace),
            (member, .unavailable(.transport(.offline)), .unavailable),
            (member, .unavailable(.protocolViolation), .unavailable),
            (member, .unavailable(.serviceUnavailable), .unavailable),
            (member, .unavailable(.identityUnavailable), .unavailable),
            (member, .targetUnavailable, .unavailable),
            (member, .loaded(Self.snapshot()), .ready),
        ]
        for (member, workspace, expected) in rows {
            let state = BlockingViewState.presentation(member: member, workspace: workspace, elapsedTime: 0)
            XCTAssertEqual(state, expected)
            XCTAssertEqual(state.signOutKey, "session.sign_out")
        }
        for state in BlockingViewState.allCases { XCTAssertEqual(state.signOutKey, "session.sign_out") }
        XCTAssertEqual(BlockingViewState.noWorkspace.actionKey, "session.check_again")
        XCTAssertEqual(BlockingViewState.slow.actionKey, "session.retry")
        XCTAssertNil(BlockingViewState.tile.titleKey)
        XCTAssertNil(BlockingViewState.loading.bodyKey)
    }

    func testInjectedClockAtBothLoadingBoundariesForMemberAndWorkspace() {
        var now: TimeInterval = 0
        let clock = BlockingLoadingTimer(now: { now })
        for (elapsed, expected): (TimeInterval, BlockingViewState) in [
            (0, .tile), (0.399, .tile), (0.4, .loading), (4.999, .loading), (5, .slow), (30, .slow),
        ] {
            now = elapsed
            let inputs: [(OrganisationChannelsLoader.Member, OrganisationChannelsLoader.Workspace)] = [
                (.loading, .hidden), (.loading, .loading), (member, .loading), (member, .hidden),
            ]
            for (member, workspace) in inputs {
                let state = BlockingViewState.presentation(member: member, workspace: workspace, elapsedTime: clock.elapsed)
                XCTAssertEqual(state, expected)
                XCTAssertFalse(state.isTerminal)
            }
        }
        for state in [BlockingViewState.unavailable, .noWorkspace, .notReady, .failed] { XCTAssertTrue(state.isTerminal) }
    }
    func testRetryAndForegroundAttemptsRestartBothLoadingBoundaries() {
        var now: TimeInterval = 0
        var progress = BlockingLoadingProgress()
        var previous = BlockingReadAttempt(isLoading: true, readAttemptID: 1)
        for attempt in [previous, BlockingReadAttempt(isLoading: true, readAttemptID: 2),
                        BlockingReadAttempt(isLoading: false, readAttemptID: 3),
                        BlockingReadAttempt(isLoading: true, readAttemptID: 4)] {
            // A new attempt renders a tile before the replacement task starts, even if loading stayed true.
            if attempt != previous { XCTAssertEqual(progress.elapsed(for: attempt), 0) }
            progress.reset(for: attempt)
            let clock = BlockingLoadingTimer(now: { now })
            for (elapsed, expected): (TimeInterval, BlockingViewState) in [(0, .tile), (0.5, .loading), (6, .slow)] {
                let start = now
                now += elapsed
                progress.advance(to: clock.elapsed, for: attempt)
                XCTAssertEqual(BlockingViewState.presentation(member: .loading, workspace: .hidden,
                    elapsedTime: progress.elapsed(for: attempt)), expected)
                now = start
            }
            if previous != attempt {
                progress.advance(to: 30, for: previous)
                XCTAssertEqual(progress.elapsed(for: attempt), 6, "an obsolete timer changed the current attempt")
            }
            previous = attempt
            now += 10
        }
    }

    func testSlowAnnouncementUsesExplanationAndTerminalAnnouncementsUseTheirTitles() {
        XCTAssertEqual(BlockingViewState.loading.announcementKey, "shell.blocked.loading")
        XCTAssertEqual(BlockingViewState.slow.announcementKey, "shell.blocked.slow")
        XCTAssertEqual(BlockingViewState.notReady.announcementKey, "shell.blocked.not_ready_title")
        XCTAssertEqual(BlockingViewState.failed.announcementKey, "shell.blocked.failed_title")
    }

    @MainActor
    func testBlockingSignOutStaysInTheSameViewportPositionAcrossStates() async throws {
        let viewport = CGRect(x: 0, y: 0, width: 393, height: 852)
        for scheme in [ColorScheme.dark, .light] {
            for size in [DynamicTypeSize.large, .accessibility3] {
                var previousFrame: CGRect?
                for state in BlockingViewState.allCases where state != .ready {
                    let appeared = expectation(description: "Sign out layout for \(state), \(scheme), \(size)")
                    var footerFrame: CGRect?
                    let view = BlockingStateView(state: state, onRetry: {}, onSignOut: {}, onSignOutLayout: { frame in
                        guard footerFrame == nil else { return }
                        footerFrame = frame
                        appeared.fulfill()
                    })
                    .environment(\.colorScheme, scheme)
                    .environment(\.dynamicTypeSize, size)
                    .frame(width: viewport.width, height: viewport.height)

                    try await withPhase1HostedView(view) { _ in
                        let result = await XCTWaiter.fulfillment(of: [appeared], timeout: 2)
                        XCTAssertEqual(result, .completed)
                    }
                    let frame = try XCTUnwrap(footerFrame)
                    XCTAssertTrue(viewport.contains(frame))
                    XCTAssertGreaterThanOrEqual(frame.height, KoderaTokens.Space.s12)
                    if let previousFrame { XCTAssertEqual(frame, previousFrame) }
                    previousFrame = frame
                }
            }
        }
    }

    @MainActor
    func testRestoringThresholdPostsOneQueuedAnnouncement() async throws {
        XCTAssertEqual(RestoringView().slowThreshold, .seconds(5))
        let notice = expectation(description: "Slow restore announcement")
        notice.assertForOverFulfill = true
        let view = RestoringView(slowThreshold: .zero)
            .environment(\.postAccessibilityAnnouncement, { argument in
                guard let announcement = argument as? NSAttributedString else {
                    XCTFail("Expected a queued announcement")
                    return
                }
                XCTAssertEqual(announcement.string, NSLocalizedString("session.restoring_slow", comment: ""))
                XCTAssertEqual(announcement.attribute(.accessibilitySpeechQueueAnnouncement, at: 0, effectiveRange: nil) as? Bool, true)
                notice.fulfill()
            })

        try await withPhase1HostedView(view) { _ in
            let result = await XCTWaiter.fulfillment(of: [notice], timeout: 2)
            XCTAssertEqual(result, .completed)
        }
    }

    @MainActor
    func testRestoringInitiallySlowPostsNoAnnouncement() async throws {
        let notice = expectation(description: "Slow restore announcement")
        notice.isInverted = true
        let view = RestoringView(slowThreshold: .milliseconds(20), isSlowInitially: true)
            .environment(\.postAccessibilityAnnouncement, { _ in notice.fulfill() })

        try await withPhase1HostedView(view) { _ in
            let result = await XCTWaiter.fulfillment(of: [notice], timeout: 0.2)
            XCTAssertEqual(result, .completed)
        }
    }

    @MainActor
    func testRestoringSlowNoticeLeavesMarkAndLabelInPlace() throws {
        func render(isSlow: Bool) throws -> Phase1RenderedView {
            try Phase1RenderedView(RestoringView(isSlowInitially: isSlow)
                .environment(\.colorScheme, .light)
                .frame(width: 393, height: 852))
        }

        let initial = try render(isSlow: false)
        let slow = try render(isSlow: true)
        let changedColumns = try XCTUnwrap(slow.changedColumns(comparedWith: initial))
        XCTAssertLessThan(changedColumns.lowerBound, initial.width / 3)
        XCTAssertGreaterThan(changedColumns.upperBound, initial.width * 2 / 3)

        let background = initial.pixel(x: 0, y: 0)
        let initialContentRows = (0..<initial.height).filter { y in
            (0..<initial.width).contains { x in initial.pixel(x: x, y: y) != background }
        }
        // The light page makes the dark mark tile measurable along with the restoring label below it.
        let markTop = try XCTUnwrap(initialContentRows.first)
        let labelBottom = try XCTUnwrap(initialContentRows.last)
        XCTAssertGreaterThan(labelBottom - markTop, Int(KMarkTileSize.lg.side))

        let firstChangedRow = try XCTUnwrap((0..<initial.height).first { y in
            (0..<initial.width).contains { x in initial.pixel(x: x, y: y) != slow.pixel(x: x, y: y) }
        })
        XCTAssertGreaterThan(firstChangedRow, labelBottom, "Only rows below the mark tile and restoring label should change")
    }

    @MainActor
    func testRestoringRendersExplicitAndSystemPalettes() throws {
        let appearances: [(KoderaTheme, ColorScheme, Color)] = [
            (.default, .light, KoderaTokens.light.page),
            (.default, .dark, KoderaTokens.dark.page),
            (KoderaTheme(theme: .dark), .light, KoderaTokens.dark.page),
            (KoderaTheme(theme: .black), .light, KoderaTokens.black.page),
            (KoderaTheme(theme: .light), .dark, KoderaTokens.light.page),
        ]
        for (theme, colorScheme, page) in appearances {
            let expected = try Phase1RenderedView(page.frame(width: 1, height: 1))
            let rendered = try Phase1RenderedView(RestoringView()
                .koderaTheme(theme)
                .environment(\.colorScheme, colorScheme)
                .frame(width: 393, height: 852))
            XCTAssertEqual(rendered.pixel(x: 5, y: 5), expected.pixel(x: 0, y: 0))
        }
    }
}
