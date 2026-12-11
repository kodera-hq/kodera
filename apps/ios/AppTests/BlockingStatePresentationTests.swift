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

}
