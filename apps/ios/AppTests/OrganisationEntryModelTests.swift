import Foundation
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

    private func model(_ script: ScriptedLookup) -> OrganisationEntryModel {
        let model = OrganisationEntryModel(configuration: configuration(),
                                           communityLookup: { await script.lookup($0) })
        model.activate()
        return model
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
}
