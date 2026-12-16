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

private final class RecentDefaultsSpy: UserDefaults, @unchecked Sendable {
    private let lock = NSLock()
    private var writes = 0
    private var removals = 0
    private var removing = false

    var mutationCount: Int { lock.withLock { writes + removals } }

    override func set(_ value: Any?, forKey defaultName: String) {
        lock.withLock {
            if !removing { writes += 1 }
        }
        super.set(value, forKey: defaultName)
    }

    override func removeObject(forKey defaultName: String) {
        lock.withLock {
            removals += 1
            removing = true
        }
        defer { lock.withLock { removing = false } }
        super.removeObject(forKey: defaultName)
    }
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

    private func model(_ script: ScriptedLookup, search: ScriptedLookup? = nil,
                       recentWorkspacesStore: RecentWorkspacesStore? = nil) -> OrganisationEntryModel {
        var searchLookup: OrganisationEntryModel.SearchLookup?
        if let search {
            searchLookup = { @Sendable (query: DiscoveryQuery) async -> AnonymousDiscoveryOutcome in
                switch query {
                case let .slug(slug): return await search.lookup(slug)
                case let .email(email): return await search.lookup(email)
                }
            }
        }
        let suiteName = "OrganisationEntryModelTests." + UUID().uuidString
        let defaults = UserDefaults(suiteName: suiteName)!
        addTeardownBlock { UserDefaults(suiteName: suiteName)?.removePersistentDomain(forName: suiteName) }
        let model = OrganisationEntryModel(configuration: configuration(),
                                           communityLookup: { await script.lookup($0) },
                                           searchLookup: searchLookup,
                                           recentWorkspacesStore: recentWorkspacesStore ?? RecentWorkspacesStore(defaults: defaults))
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
        XCTAssertFalse(model.canSubmitSearch)
        let running = try XCTUnwrap(model.lookupTask)
        await fulfillment(of: [search.entered], timeout: 5)
        model.beginAttempt(.community(.enter))
        model.startCommunityAccess { _, _ in }
        XCTAssertTrue(model.quickEntryBusy)
        XCTAssertFalse(model.isLoading, "a manual search kept running beside the Community attempt")
        XCTAssertEqual(model.presentation, .cancelled)
        XCTAssertFalse(model.canLookup)
        XCTAssertFalse(model.canSubmitSearch)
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
        let kinds: [StartButtonStyle.Kind] = [.prominent, .secondary, .link]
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

    private func recentDefaults() throws -> (name: String, defaults: UserDefaults) {
        let name = "RecentWorkspacesTests." + UUID().uuidString
        return (name, try XCTUnwrap(UserDefaults(suiteName: name)))
    }

    func testRecentStoreMaintainsMRUOrderDeduplicatesCapsAndClears() throws {
        let (name, defaults) = try recentDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = RecentWorkspacesStore(defaults: defaults)
        XCTAssertTrue(store.load().isEmpty)
        for index in 1...7 {
            store.record(slug: "space0\(index)", displayName: "Workspace \(index)")
        }
        XCTAssertEqual(store.load().map(\.slug), ["space07", "space06", "space05", "space04", "space03"])
        let updated = store.record(slug: "space04", displayName: "Renamed workspace")
        XCTAssertEqual(updated.map(\.slug), ["space04", "space07", "space06", "space05", "space03"])
        XCTAssertEqual(updated.first?.displayName, "Renamed workspace")
        XCTAssertEqual(RecentWorkspacesStore(defaults: defaults).load(), updated)
        store.clear()
        XCTAssertTrue(store.load().isEmpty)
        XCTAssertNil(defaults.object(forKey: "kodera.recent_workspaces.v1"))
    }

    func testRecentStoreRejectsInvalidAndNonCanonicalSlugsOnSaveAndLoad() throws {
        let (name, defaults) = try recentDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = RecentWorkspacesStore(defaults: defaults)
        let valid = RecentWorkspace(slug: "atelier", displayName: "Atelier")
        let invalid = ["", "abc", "Atelier", " atelier", "atelier ", "-atelier", "atelier-",
                       "ate_lier", "ate lier", "atelïer", "atelier\n", String(repeating: "a", count: 21),
                       "atelier.example", "https://atelier.test", "ada@atelier.test"]
        store.record(slug: valid.slug, displayName: valid.displayName)
        for slug in invalid {
            XCTAssertEqual(store.record(slug: slug, displayName: "Ignored"), [valid], slug)
        }
        let poisoned = invalid.map { RecentWorkspace(slug: $0, displayName: "Ignored") } + [valid, valid]
        defaults.set(try JSONEncoder().encode(poisoned), forKey: "kodera.recent_workspaces.v1")
        XCTAssertEqual(store.load(), [valid])
        let stored = try XCTUnwrap(defaults.data(forKey: "kodera.recent_workspaces.v1"))
        XCTAssertEqual(try JSONDecoder().decode([RecentWorkspace].self, from: stored), [valid])
    }

    func testRecentStoreFailsClosedOnCorruptJSONAndWrongTypes() throws {
        let (name, defaults) = try recentDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = RecentWorkspacesStore(defaults: defaults)
        for raw in ["{broken", "null", "{}", "[{\"slug\":\"atelier\"}]", "[42]"] {
            defaults.set(Data(raw.utf8), forKey: "kodera.recent_workspaces.v1")
            XCTAssertTrue(store.load().isEmpty)
            XCTAssertNil(defaults.object(forKey: "kodera.recent_workspaces.v1"))
        }
        defaults.set("wrong storage type", forKey: "kodera.recent_workspaces.v1")
        XCTAssertTrue(store.load().isEmpty)
        XCTAssertNil(defaults.object(forKey: "kodera.recent_workspaces.v1"))
    }

    func testRecentStoreSanitizesNamesOnSaveAndLoadAndBoundsLoadedHistory() throws {
        let (name, defaults) = try recentDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = RecentWorkspacesStore(defaults: defaults)
        XCTAssertEqual(store.record(slug: "atelier", displayName: "\0At\nel\tier\u{7F}").first?.displayName, "Atelier")
        XCTAssertEqual(store.record(slug: "atelier", displayName: " \n\t ").first?.displayName, "atelier")
        let longName = String(repeating: "é", count: 100)
        XCTAssertEqual(store.record(slug: "atelier", displayName: longName).first?.displayName, String(longName.prefix(80)))
        let raw = (1...7).map { RecentWorkspace(slug: "space0\($0)", displayName: "\0" + longName + "\n") }
        defaults.set(try JSONEncoder().encode(raw), forKey: "kodera.recent_workspaces.v1")
        let loaded = store.load()
        XCTAssertEqual(loaded.map(\.slug), ["space01", "space02", "space03", "space04", "space05"])
        XCTAssertTrue(loaded.allSatisfy { $0.displayName == String(longName.prefix(80)) })
        defaults.set(try JSONEncoder().encode([RecentWorkspace(slug: "atelier", displayName: "\0\n\t")]),
                     forKey: "kodera.recent_workspaces.v1")
        XCTAssertEqual(store.load(), [RecentWorkspace(slug: "atelier", displayName: "atelier")])
    }

    func testRecentStoreBoundsCombiningMarkNamesAndRoundTripsThePayload() throws {
        let (name, defaults) = try recentDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = RecentWorkspacesStore(defaults: defaults)
        let combiningCharacter = "a" + String(repeating: "\u{0301}", count: 40)
        let boundedName = String(repeating: combiningCharacter, count: 2)
        let zalgoName = String(repeating: combiningCharacter, count: 80)
        let oversizedCharacter = "a" + String(repeating: "\u{0301}", count: 3000)
        XCTAssertEqual(oversizedCharacter.count, 1)
        XCTAssertGreaterThan(try JSONEncoder().encode([
            RecentWorkspace(slug: "atelier", displayName: oversizedCharacter)
        ]).count, 4096)
        for index in 1...5 {
            let entries = store.record(slug: "space0\(index)", displayName: zalgoName)
            XCTAssertEqual(entries.first?.displayName, boundedName,
                           "The byte limit must preserve whole combining characters")
            XCTAssertTrue(entries.allSatisfy { $0.displayName.count <= 80 && $0.displayName.utf8.count <= 240 })
            let data = try XCTUnwrap(defaults.data(forKey: "kodera.recent_workspaces.v1"))
            XCTAssertLessThanOrEqual(data.count, 4096)
            XCTAssertEqual(try JSONDecoder().decode([RecentWorkspace].self, from: data), entries)
            XCTAssertEqual(RecentWorkspacesStore(defaults: defaults).load(), entries)
        }
        let entries = store.record(slug: "atelier", displayName: oversizedCharacter)
        XCTAssertEqual(entries.first?.displayName, "atelier",
                       "A single character exceeding the byte limit must use the slug fallback")
        let data = try XCTUnwrap(defaults.data(forKey: "kodera.recent_workspaces.v1"))
        XCTAssertLessThanOrEqual(data.count, 4096)
        XCTAssertEqual(RecentWorkspacesStore(defaults: defaults).load(), entries)
    }

    func testRecentStoreStripsHiddenFormattingAndSeparatorsAndCollapsesWhitespace() throws {
        let (name, defaults) = try recentDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = RecentWorkspacesStore(defaults: defaults)
        let dirty = RecentWorkspace(slug: "atelier",
            displayName: "  At\u{202E}\u{200B}e\u{200D}l\u{FEFF}ier\u{2028}\u{2029}\0\u{7F}   Coop\u{00A0}  team  ")
        let clean = RecentWorkspace(slug: "atelier", displayName: "Atelier Coop team")
        XCTAssertEqual(store.record(slug: dirty.slug, displayName: dirty.displayName), [clean])
        defaults.set(try JSONEncoder().encode([dirty]), forKey: "kodera.recent_workspaces.v1")
        XCTAssertEqual(store.load(), [clean])
        let data = try XCTUnwrap(defaults.data(forKey: "kodera.recent_workspaces.v1"))
        XCTAssertEqual(try JSONDecoder().decode([RecentWorkspace].self, from: data), [clean])
    }

    func testRecentStoreRejectsPayloadsAbove4096Bytes() throws {
        let (name, defaults) = try recentDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = RecentWorkspacesStore(defaults: defaults)
        let entries = [RecentWorkspace(slug: "atelier", displayName: "Atelier")]
        var data = try JSONEncoder().encode(entries)
        data.append(Data(repeating: 0x20, count: 4096 - data.count))
        defaults.set(data, forKey: "kodera.recent_workspaces.v1")
        XCTAssertEqual(store.load(), entries)
        data.append(0x20)
        XCTAssertEqual(data.count, 4097)
        defaults.set(data, forKey: "kodera.recent_workspaces.v1")
        XCTAssertTrue(store.load().isEmpty)
        XCTAssertNil(defaults.object(forKey: "kodera.recent_workspaces.v1"))
    }

    func testRecentStoreCleanLoadsMakeNoRedundantDefaultsWrites() throws {
        let name = "RecentDefaultsSpyTests." + UUID().uuidString
        let defaults = try XCTUnwrap(RecentDefaultsSpy(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let store = RecentWorkspacesStore(defaults: defaults)
        XCTAssertTrue(store.load().isEmpty)
        XCTAssertTrue(store.load().isEmpty)
        XCTAssertEqual(defaults.mutationCount, 0)
        let entries = [RecentWorkspace(slug: "atelier", displayName: "Atelier")]
        defaults.set(try JSONEncoder().encode(entries), forKey: "kodera.recent_workspaces.v1")
        let before = defaults.mutationCount
        XCTAssertEqual(store.load(), entries)
        XCTAssertEqual(store.load(), entries)
        XCTAssertEqual(defaults.mutationCount, before)
        defaults.set(Data("{broken".utf8), forKey: "kodera.recent_workspaces.v1")
        let beforeRepair = defaults.mutationCount
        XCTAssertTrue(store.load().isEmpty)
        XCTAssertEqual(defaults.mutationCount, beforeRepair + 1)
        XCTAssertTrue(store.load().isEmpty)
        XCTAssertEqual(defaults.mutationCount, beforeRepair + 1)
    }

    func testRecentStoreSerializesOnlySlugAndDisplayName() throws {
        let (name, defaults) = try recentDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = RecentWorkspacesStore(defaults: defaults)
        store.record(slug: "atelier", displayName: "Atelier")
        let data = try XCTUnwrap(defaults.data(forKey: "kodera.recent_workspaces.v1"))
        let entries = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [[String: String]])
        XCTAssertEqual(entries.count, 1)
        XCTAssertEqual(Set(try XCTUnwrap(entries.first).keys), Set(["slug", "displayName"]))
        let serialized = String(decoding: data, as: UTF8.self).lowercased()
        for forbidden in ["issuer", "url", "email", "token"] {
            XCTAssertFalse(serialized.contains(forbidden))
        }
    }

    func testOnlyVerifiedDiscoverySelectionsBecomeRecentWorkspaces() async throws {
        let (name, defaults) = try recentDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = RecentWorkspacesStore(defaults: defaults)
        let search = ScriptedLookup()
        let model = model(ScriptedLookup(), search: search, recentWorkspacesStore: store)
        defer { model.deactivate() }
        model.slugInput = "atelier"
        XCTAssertTrue(model.recentWorkspaces.isEmpty, "Typing is not discovery")
        model.lookup()
        var running = try XCTUnwrap(model.lookupTask)
        search.answer(.result(.noMatch))
        await running.value
        XCTAssertTrue(model.recentWorkspaces.isEmpty)
        model.lookup()
        running = try XCTUnwrap(model.lookupTask)
        search.answer(.failure(.transport(.offline)))
        await running.value
        XCTAssertTrue(model.recentWorkspaces.isEmpty)
        model.lookup()
        running = try XCTUnwrap(model.lookupTask)
        search.answer(.result(.multiple([workspace(), community()])))
        await running.value
        XCTAssertTrue(model.recentWorkspaces.isEmpty, "Candidates have not been selected")
        model.select(organisationId: workspace().organisationId)
        let atelier = RecentWorkspace(slug: "atelier", displayName: "Atelier")
        XCTAssertEqual(model.recentWorkspaces, [atelier])
        XCTAssertEqual(store.load(), [atelier])
        model.reset()
        XCTAssertEqual(model.recentWorkspaces, [atelier])
        model.slugInput = "community"
        model.lookup()
        running = try XCTUnwrap(model.lookupTask)
        search.answer(.result(.single(community())))
        await running.value
        XCTAssertEqual(model.recentWorkspaces, [RecentWorkspace(slug: "community", displayName: "Community"), atelier])
        XCTAssertEqual(store.load(), model.recentWorkspaces)
    }

    func testCancelledDiscoveryNeverRecordsItsLateSelection() async throws {
        let (name, defaults) = try recentDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let search = ScriptedLookup()
        let model = model(ScriptedLookup(), search: search, recentWorkspacesStore: RecentWorkspacesStore(defaults: defaults))
        defer { model.deactivate() }
        model.slugInput = "atelier"
        model.lookup()
        let running = try XCTUnwrap(model.lookupTask)
        model.cancelLookup()
        search.answer(.result(.single(workspace())))
        await running.value
        XCTAssertTrue(model.recentWorkspaces.isEmpty)
        XCTAssertNil(defaults.object(forKey: "kodera.recent_workspaces.v1"))
    }

    func testSelectingARecentWorkspaceRepeatsDiscoveryAndClearingHonorsTheAttemptLock() async throws {
        let (name, defaults) = try recentDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = RecentWorkspacesStore(defaults: defaults)
        let recent = RecentWorkspace(slug: "atelier", displayName: "Previously named workspace")
        store.record(slug: recent.slug, displayName: recent.displayName)
        let search = ScriptedLookup()
        let model = model(ScriptedLookup(), search: search, recentWorkspacesStore: store)
        defer { model.deactivate() }
        XCTAssertEqual(model.recentWorkspaces, [recent])
        model.slugInput = "community"
        model.selectRecentWorkspace(recent)
        XCTAssertEqual(model.organisationSlug, "atelier")
        XCTAssertTrue(model.isLoading)
        XCTAssertNil(model.signInOrganisation, "A local hint cannot supply sign-in authority")
        let running = try XCTUnwrap(model.lookupTask)
        search.answer(.result(.single(workspace())))
        await running.value
        XCTAssertEqual(search.slugs, ["atelier"])
        XCTAssertEqual(model.signInOrganisation, workspace())
        XCTAssertEqual(model.recentWorkspaces, [RecentWorkspace(slug: "atelier", displayName: "Atelier")])
        model.beginAttempt(.organisation(workspace()))
        model.selectRecentWorkspace(RecentWorkspace(slug: "community", displayName: "Community"))
        model.clearRecentWorkspaces()
        XCTAssertEqual(model.organisationSlug, "atelier")
        XCTAssertEqual(store.load().count, 1)
        XCTAssertEqual(model.recentWorkspaces.count, 1)
        XCTAssertNil(model.lookupTask)
        model.endAttempt()
        model.clearRecentWorkspaces()
        XCTAssertTrue(model.recentWorkspaces.isEmpty)
        XCTAssertTrue(store.load().isEmpty)
    }

    func testInvalidInputIsPresentedOnlyOnSubmitAndEditingClearsIt() throws {
        let (name, defaults) = try recentDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let search = ScriptedLookup()
        let model = model(ScriptedLookup(), search: search, recentWorkspacesStore: RecentWorkspacesStore(defaults: defaults))
        defer { model.deactivate() }
        XCTAssertEqual(model.presentation, .ready)
        model.slugInput = "ab"
        XCTAssertEqual(model.presentation, .ready)
        XCTAssertFalse(model.canLookup)
        XCTAssertTrue(model.canSubmitSearch)
        model.lookup()
        XCTAssertEqual(model.presentation, .invalidInput)
        XCTAssertEqual(model.messageKey, "discovery.input_rules")
        XCTAssertNil(model.lookupTask)
        model.slugInput = "abc"
        XCTAssertEqual(model.presentation, .ready, "Editing clears the error even before the input is valid")
        XCTAssertTrue(search.slugs.isEmpty)
        XCTAssertTrue(model.recentWorkspaces.isEmpty)
    }

    func testSearchSubmissionAcceptsInvalidNonEmptyInputAndExplainsIt() {
        let model = model(ScriptedLookup())
        defer { model.deactivate() }
        for empty in ["", " \n\t "] {
            model.slugInput = empty
            XCTAssertFalse(model.canSubmitSearch)
            XCTAssertFalse(model.canLookup)
        }
        for invalid in ["ab", "my_org", "  ab  "] {
            model.slugInput = invalid
            XCTAssertTrue(model.canSubmitSearch)
            XCTAssertFalse(model.canLookup)
            model.lookup()
            XCTAssertEqual(model.presentation, .invalidInput)
            XCTAssertEqual(model.messageKey, "discovery.input_rules")
            XCTAssertNil(model.lookupTask)
        }
        model.beginAttempt(.community(.enter))
        XCTAssertFalse(model.canSubmitSearch)
        model.endAttempt()
        XCTAssertTrue(model.canSubmitSearch)
        model.deactivate()
        XCTAssertTrue(model.canSubmitSearch)
        model.lookup()
        XCTAssertEqual(model.presentation, .notConfigured)
    }

    func testRecentWorkspaceCannotReuseAuthorityWhenDiscoveryNoLongerFindsIt() async throws {
        let (name, defaults) = try recentDefaults()
        defer { defaults.removePersistentDomain(forName: name) }
        let store = RecentWorkspacesStore(defaults: defaults)
        let search = ScriptedLookup()
        let model = model(ScriptedLookup(), search: search, recentWorkspacesStore: store)
        defer { model.deactivate() }
        try await select(model, search)
        let recent = try XCTUnwrap(model.recentWorkspaces.first)
        model.selectRecentWorkspace(recent)
        XCTAssertTrue(model.isLoading)
        XCTAssertNil(model.signInOrganisation)
        let running = try XCTUnwrap(model.lookupTask)
        search.answer(.result(.noMatch))
        await running.value
        XCTAssertEqual(search.slugs, ["atelier", "atelier"])
        XCTAssertEqual(model.presentation, .noOrganisation)
        XCTAssertNil(model.signInOrganisation)
        XCTAssertEqual(store.load(), [recent], "History is only a navigation hint")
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
