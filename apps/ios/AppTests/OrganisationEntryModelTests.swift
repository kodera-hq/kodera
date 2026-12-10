import Foundation
import SwiftUI
import UIKit
import XCTest
import KoderaAuth
@testable import Kodera
@testable import KoderaClient

/// A Community lookup the test answers by hand.
private final class ScriptedLookup: @unchecked Sendable {
    let entered = XCTestExpectation(description: "the Community lookup started")
    private let lock = NSLock()
    private var waiting: CheckedContinuation<AnonymousDiscoveryOutcome, Never>?
    private var ready: AnonymousDiscoveryOutcome?
    private(set) var slugs: [String] = []

    init() { entered.assertForOverFulfill = false }

    func lookup(_ slug: String) async -> AnonymousDiscoveryOutcome {
        await withCheckedContinuation { continuation in
            let answer = lock.withLock { () -> AnonymousDiscoveryOutcome? in
                slugs.append(slug)
                if let ready { self.ready = nil; return ready }
                waiting = continuation
                return nil
            }
            entered.fulfill()
            if let answer { continuation.resume(returning: answer) }
        }
    }

    func answer(_ outcome: AnonymousDiscoveryOutcome) {
        let pending = lock.withLock { () -> CheckedContinuation<AnonymousDiscoveryOutcome, Never>? in
            guard let waiting else { ready = outcome; return nil }
            self.waiting = nil
            return waiting
        }
        pending?.resume(returning: outcome)
    }
}

@MainActor
private final class Verified {
    var organisations: [String] = []
}

@MainActor
final class OrganisationEntryModelTests: XCTestCase {
    private func configuration() -> AppConfiguration {
        AppConfiguration.read({ key in
            switch key {
            case "KoderaCoreOrigin": "https://api.kodera.test"
            case "KoderaIssuerOrigins": "https://auth.kodera.test"
            case "KoderaClientID": "synthetic-client"
            default: ""
            }
        }, loopback: .refuse, admitsDevelopmentIssuer: false)
    }

    private func community() -> AnonymousOrganisationMetadata {
        AnonymousOrganisationMetadata(
            organisationId: "01935800-0000-7000-8000-000000000009",
            organisationSlug: OrganisationEntryModel.communitySlug,
            displayName: "Community",
            realm: "community",
            issuer: "https://auth.kodera.test/realms/community",
            openidConfigurationURL: "https://auth.kodera.test/realms/community/.well-known/openid-configuration"
        )
    }

    private func workspace() -> AnonymousOrganisationMetadata {
        AnonymousOrganisationMetadata(
            organisationId: "01935800-0000-7000-8000-000000000010",
            organisationSlug: "atelier",
            displayName: "Atelier",
            realm: "atelier",
            issuer: "https://auth.kodera.test/realms/atelier",
            openidConfigurationURL: "https://auth.kodera.test/realms/atelier/.well-known/openid-configuration"
        )
    }

    private func model(_ script: ScriptedLookup, search: ScriptedLookup? = nil) -> OrganisationEntryModel {
        var searchLookup: OrganisationEntryModel.SearchLookup?
        if let search {
            searchLookup = { @Sendable (query: DiscoveryQuery) async -> AnonymousDiscoveryOutcome in
                switch query {
                case let .slug(slug): return await search.lookup(slug)
                case let .email(email): return await search.lookup(email)
                }
            }
        }
        let model = OrganisationEntryModel(configuration: configuration(),
                                           communityLookup: { await script.lookup($0) },
                                           searchLookup: searchLookup)
        model.activate()
        return model
    }

    /// Finds `workspace()` through the manual search, as the member does before tapping Sign in.
    private func select(_ model: OrganisationEntryModel, _ search: ScriptedLookup) async throws {
        model.updateSlug("atelier")
        model.lookup()
        let lookup = try XCTUnwrap(model.lookupTask)
        search.answer(.result(.single(workspace())))
        await lookup.value
        XCTAssertEqual(model.selected, workspace())
    }

    /// Search and sign-in never run together, so the screen shows one indicator and one Cancel: starting an
    /// attempt stops a manual search still running, and no search starts while the attempt runs.
    func testAnAttemptStopsTheRunningSearchAndNoSearchStartsDuringIt() async throws {
        let script = ScriptedLookup()
        let search = ScriptedLookup()
        let model = model(script, search: search)
        model.updateSlug("atelier")
        model.lookup()
        XCTAssertTrue(model.isLoading)
        let running = try XCTUnwrap(model.lookupTask)
        await fulfillment(of: [search.entered], timeout: 5)
        model.beginAttempt(.community(.enter))
        model.startCommunityAccess { _, _ in }
        XCTAssertTrue(model.quickEntryBusy)
        XCTAssertFalse(model.isLoading, "a manual search kept running beside the Community attempt")
        XCTAssertEqual(model.presentation, .cancelled)
        XCTAssertFalse(model.canLookup)
        model.lookup()
        XCTAssertFalse(model.isLoading, "a manual search started during the attempt")
        XCTAssertEqual(search.slugs, ["atelier"])
        search.answer(.result(.single(workspace())))
        await running.value
        XCTAssertNil(model.selected, "the stopped search's answer reached the form")
        let lookup = try XCTUnwrap(model.quickEntryTask)
        script.answer(.result(.single(community())))
        await lookup.value
        model.endAttempt()
        XCTAssertTrue(model.canLookup)
    }

    /// A workspace sign-in keeps its busy button and Cancel until it returns, bound to the attempt and not
    /// to the form: editing, clearing, choosing, collapsing the disclosure and backgrounding change nothing.
    func testAWorkspaceAttemptKeepsItsButtonWhateverTheFormDoes() async throws {
        let search = ScriptedLookup()
        let model = model(ScriptedLookup(), search: search)
        model.otherWorkspaceExpandedInput = true
        try await select(model, search)
        let organisation = workspace()
        model.beginAttempt(.organisation(organisation))
        XCTAssertTrue(model.isLocked)
        model.updateSlug("someone@example.org")
        model.reset()
        model.select(organisationId: "01935800-0000-7000-8000-000000000011")
        XCTAssertEqual(model.organisationSlug, "atelier")
        XCTAssertEqual(model.selected, organisation)
        model.otherWorkspaceExpandedInput = false
        XCTAssertTrue(model.isOtherWorkspaceExpanded, "the disclosure hid the running attempt's Cancel")
        model.deactivate()
        model.activate()
        XCTAssertNil(model.selected)
        XCTAssertEqual(model.signInOrganisation, organisation, "backgrounding removed the busy button and Cancel")
        XCTAssertEqual(model.attempt, .organisation(organisation))
        XCTAssertTrue(model.isOtherWorkspaceExpanded)
        model.endAttempt()
        XCTAssertNil(model.signInOrganisation)
        model.otherWorkspaceExpandedInput = false
        XCTAssertFalse(model.isOtherWorkspaceExpanded)
        model.updateSlug("someone@example.org")
        XCTAssertEqual(model.organisationSlug, "someone@example.org")
    }

    /// A Community attempt locks the form too, but leaves the disclosure free: its button is not inside it.
    func testACommunityAttemptLocksTheFormButNotTheDisclosure() async throws {
        let script = ScriptedLookup()
        let model = model(script, search: ScriptedLookup())
        model.otherWorkspaceExpandedInput = true
        model.beginAttempt(.community(.create))
        model.startCommunityAccess(prompt: .create) { _, _ in }
        model.updateSlug("atelier")
        XCTAssertEqual(model.organisationSlug, "")
        model.otherWorkspaceExpandedInput = false
        XCTAssertFalse(model.isOtherWorkspaceExpanded)
        let lookup = try XCTUnwrap(model.quickEntryTask)
        script.answer(.result(.single(community())))
        await lookup.value
        model.endAttempt()
        XCTAssertFalse(model.isLocked)
    }

    /// Cancel during the Community lookup: the lookup stops at once, and its answer, when it comes, never
    /// reaches `onVerified`, so the attempt never reaches sign-in.
    func testCancellingTheCommunityLookupKeepsItsAnswerFromSigningIn() async throws {
        let script = ScriptedLookup()
        let model = model(script)
        let verified = Verified()
        model.startCommunityAccess { organisation, _ in verified.organisations.append(organisation.organisationSlug) }
        XCTAssertTrue(model.quickEntryBusy)
        let lookup = try XCTUnwrap(model.quickEntryTask)
        await fulfillment(of: [script.entered], timeout: 5)
        model.cancelQuickEntry()
        XCTAssertFalse(model.quickEntryBusy)
        XCTAssertNil(model.quickEntryTask)
        script.answer(.result(.single(community())))
        await lookup.value
        XCTAssertTrue(verified.organisations.isEmpty, "a cancelled lookup started sign-in")
        XCTAssertNil(model.quickEntryErrorKey)
        XCTAssertFalse(model.quickEntryBusy)
    }

    /// A lookup that is not cancelled hands the Community organisation to sign-in once.
    func testAnUncancelledCommunityLookupStartsSignInOnce() async throws {
        let script = ScriptedLookup()
        let model = model(script)
        let verified = Verified()
        model.startCommunityAccess(prompt: .create) { organisation, prompt in
            XCTAssertEqual(prompt, .create)
            verified.organisations.append(organisation.organisationSlug)
        }
        let lookup = try XCTUnwrap(model.quickEntryTask)
        script.answer(.result(.single(community())))
        await lookup.value
        XCTAssertEqual(verified.organisations, [OrganisationEntryModel.communitySlug])
        XCTAssertEqual(script.slugs, [OrganisationEntryModel.communitySlug])
        XCTAssertFalse(model.quickEntryBusy)
    }

    /// After a cancel, a new start runs its own lookup; the cancelled one's answer reaches neither.
    func testANewLookupAfterACancelIsNotReachedByTheOldAnswer() async throws {
        let first = ScriptedLookup()
        let model = model(first)
        let verified = Verified()
        model.startCommunityAccess { organisation, _ in verified.organisations.append("old " + organisation.organisationSlug) }
        let old = try XCTUnwrap(model.quickEntryTask)
        await fulfillment(of: [first.entered], timeout: 5)
        model.cancelQuickEntry()
        model.startCommunityAccess { organisation, _ in verified.organisations.append("new " + organisation.organisationSlug) }
        XCTAssertTrue(model.quickEntryBusy)
        let current = try XCTUnwrap(model.quickEntryTask)
        first.answer(.result(.single(community())))
        await old.value
        XCTAssertTrue(verified.organisations.isEmpty)
        XCTAssertTrue(model.quickEntryBusy, "the old answer ended the new lookup")
        first.answer(.result(.single(community())))
        await current.value
        XCTAssertEqual(verified.organisations, ["new " + OrganisationEntryModel.communitySlug])
    }

    /// A failed lookup is the notice under the start buttons; a new attempt elsewhere clears it.
    func testACommunityFailureIsClearedByTheNextAttempt() async throws {
        let script = ScriptedLookup()
        let model = model(script)
        model.startCommunityAccess { _, _ in XCTFail("nothing was found") }
        let lookup = try XCTUnwrap(model.quickEntryTask)
        script.answer(.failure(.transport(.offline)))
        await lookup.value
        XCTAssertEqual(model.quickEntryErrorKey, "discovery.offline")
        model.clearQuickEntryError()
        XCTAssertNil(model.quickEntryErrorKey)
    }

    /// The manual search's failures are the errors shown under the field; progress and results are not.
    func testOnlySearchFailuresUseTheErrorStyle() {
        let organisation = community()
        let failures: [DiscoveryPresentation] = [.noOrganisation, .tryAgainLater, .networkError(.offline),
                                                 .serviceUnavailable, .requestRefused, .invalidResponse,
                                                 .invalidInput, .notConfigured]
        for presentation in failures {
            XCTAssertTrue(OrganisationEntryModel.isFailure(presentation), "\(presentation)")
        }
        let neutral: [DiscoveryPresentation] = [.ready, .searching, .cancelled, .found(organisation),
                                                .severalCandidates([organisation])]
        for presentation in neutral {
            XCTAssertFalse(OrganisationEntryModel.isFailure(presentation), "\(presentation)")
        }
        XCTAssertTrue(OrganisationEntryView.isNeutralNotice("signin.cancelled"))
        XCTAssertTrue(OrganisationEntryView.isNeutralNotice("session.ended"))
        XCTAssertFalse(OrganisationEntryView.isNeutralNotice("signin.refused"))
        XCTAssertFalse(OrganisationEntryView.isNeutralNotice("session.not_wiped"))
    }

    /// Every start button state, the busy one first, keeps its label and spinner at WCAG AA (4.5:1) over its
    /// fill in the light and dark palettes; busy and waiting look different.
    func testStartButtonLabelsMeetAAContrastInEveryStateAndPalette() {
        let palettes: [(String, KoderaTokens.Palette)] = [("light", KoderaTokens.light), ("dark", KoderaTokens.dark)]
        let kinds: [StartButtonStyle.Kind] = [.prominent, .secondary]
        let phases: [StartButtonStyle.Phase] = [.busy, .waiting, .ready]
        for (name, palette) in palettes {
            for kind in kinds {
                for phase in phases {
                    for pressed in [false, true] {
                        let colors = StartButtonStyle.colors(kind: kind, phase: phase, pressed: pressed,
                                                             palette: palette)
                        let ratio = Self.contrast(colors.label, colors.fill)
                        XCTAssertGreaterThanOrEqual(ratio, 4.5, "\(name) \(kind) \(phase) pressed=\(pressed): \(ratio)")
                    }
                }
            }
            let busy = StartButtonStyle.colors(kind: .prominent, phase: .busy, pressed: false, palette: palette)
            let waiting = StartButtonStyle.colors(kind: .prominent, phase: .waiting, pressed: false, palette: palette)
            XCTAssertNotEqual(Self.components(busy.fill), Self.components(waiting.fill), name)
        }
    }

    /// At the accessibility text sizes the labels get the full width (Search and Clear stack); below, side by side.
    func testControlsStackOnlyAtTheAccessibilityTextSizes() {
        for size in DynamicTypeSize.allCases {
            XCTAssertEqual(OrganisationEntryView.stacksControls(at: size), size.isAccessibilitySize, "\(size)")
        }
        XCTAssertTrue(OrganisationEntryView.stacksControls(at: .accessibility3))
        XCTAssertFalse(OrganisationEntryView.stacksControls(at: .xxxLarge))
    }

    private static func components(_ color: Color) -> [CGFloat] {
        var red: CGFloat = 0, green: CGFloat = 0, blue: CGFloat = 0, alpha: CGFloat = 0
        XCTAssertTrue(UIColor(color).getRed(&red, green: &green, blue: &blue, alpha: &alpha))
        XCTAssertEqual(alpha, 1, accuracy: 0.001)
        return [red, green, blue]
    }

    /// WCAG 2.x relative-luminance contrast ratio.
    static func contrast(_ first: Color, _ second: Color) -> Double {
        func luminance(_ color: Color) -> Double {
            let linear = components(color).map { value -> Double in
                let channel = Double(value)
                return channel <= 0.04045 ? channel / 12.92 : pow((channel + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * linear[0] + 0.7152 * linear[1] + 0.0722 * linear[2]
        }
        let (a, b) = (luminance(first), luminance(second))
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }
}
