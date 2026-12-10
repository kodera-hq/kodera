import Foundation
import XCTest
@testable import Kodera
@testable import KoderaClient

/// The You tab shows the title, the member card and Sign out; developer diagnostics exist in DEBUG builds only.
@MainActor
final class ProfileLayoutTests: XCTestCase {
    func testReleaseSectionsAreExactlyTitleMemberAndSignOut() {
        XCTAssertEqual(ProfileLayout.sections(isDebug: false), [.title, .member, .signOut])
    }

    func testDebugSectionsAddTheDiagnosticsRowBelowSignOut() {
        XCTAssertEqual(ProfileLayout.sections(isDebug: true), [.title, .member, .signOut, .diagnostics])
    }

#if DEBUG
    func testThisDebugBuildShowsTheDiagnosticsRow() {
        XCTAssertEqual(ProfileLayout.current, ProfileLayout.sections(isDebug: true))
    }

    func testDiagnosticsShowsTheSixCardsInOrder() {
        XCTAssertEqual(DeveloperDiagnosticsView.cards, [
            .voiceCallDock,
            .passkeyDeviceBinding,
            .docsWorkspace,
            .soundPreferences,
            .channelPoll,
            .workspacePreferences,
        ])
    }
#endif

    func testDiagnosticsCopyResolvesInFrenchAndEnglish() throws {
        let expected: [String: (fr: String, en: String)] = [
            "diagnostics.open": ("Diagnostics développeur", "Developer diagnostics"),
            "diagnostics.title": ("Diagnostics développeur", "Developer diagnostics"),
            "diagnostics.notice": ("Visible uniquement dans les versions de développement.", "Only shown in development builds."),
            "diagnostics.back": ("Retour", "Back"),
        ]
        let french = try localisedBundle("fr")
        let english = try localisedBundle("en")
        for (key, value) in expected {
            XCTAssertEqual(french.localizedString(forKey: key, value: nil, table: nil), value.fr, key)
            XCTAssertEqual(english.localizedString(forKey: key, value: nil, table: nil), value.en, key)
        }
    }

    private func localisedBundle(_ language: String) throws -> Bundle {
        let path = try XCTUnwrap(Bundle.main.path(forResource: language, ofType: "lproj"), "no \(language).lproj")
        return try XCTUnwrap(Bundle(path: path))
    }
}

/// The channel list shows what the server returned and derives nothing from a name.
final class ChannelListEntryTests: XCTestCase {
    private let organisationId = "11111111-1111-4111-8111-111111111111"

    func testNamesThatUsedToMatchTheCommunityStructureAddNoSubtitleBadgeOrInvite() {
        let snapshot = workspace(
            categories: [
                ("33333333-3333-4333-8333-333333333331", "Core Kodera", ["strategy", "dev"]),
                ("33333333-3333-4333-8333-333333333332", "Design Partners", ["partner-onboarding"]),
            ],
            uncategorised: ["ops-oncall"]
        )
        let entries = ChannelListEntry.entries(for: snapshot)

        XCTAssertEqual(entries.map(describe), [
            "uncategorised",
            "#ops-oncall",
            "header:Core Kodera",
            "#strategy",
            "#dev",
            "header:Design Partners",
            "#partner-onboarding",
        ])
    }

    func testTheListHasTheSameShapeWhateverTheNames() {
        let telling = workspace(
            categories: [("33333333-3333-4333-8333-333333333331", "Core Kodera", ["strategy", "kodera-git-tracker"])],
            uncategorised: []
        )
        let neutral = workspace(
            categories: [("33333333-3333-4333-8333-333333333331", "Alpha", ["beta", "gamma"])],
            uncategorised: []
        )

        XCTAssertEqual(
            ChannelListEntry.entries(for: telling).map(shape),
            ChannelListEntry.entries(for: neutral).map(shape)
        )
        XCTAssertEqual(ChannelListEntry.entries(for: telling).first, .categoryHeader(
            id: "33333333-3333-4333-8333-333333333331",
            title: "Core Kodera"
        ))
    }

    func testEntryIdentitiesAreUniqueAcrossHeadersAndChannels() {
        let snapshot = workspace(
            categories: [("same", "Same", ["same"])],
            uncategorised: ["other"]
        )
        let ids = ChannelListEntry.entries(for: snapshot).map(\.id)
        XCTAssertEqual(Set(ids).count, ids.count)
    }

    private func workspace(categories: [(id: String, name: String, channels: [String])], uncategorised: [String]) -> WorkspaceSnapshot {
        WorkspaceSnapshot(
            organisationId: organisationId,
            state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false,
            id: nil,
            categories: categories.map { category in
                WorkspaceCategory(
                    id: category.id,
                    name: category.name,
                    templateKey: nil,
                    channels: category.channels.map(channel)
                )
            },
            uncategorisedChannels: uncategorised.map(channel)
        )
    }

    private func channel(_ name: String) -> WorkspaceChannel {
        WorkspaceChannel(id: "channel-" + name, kind: .text, name: name, templateKey: nil, topic: "",
                         lifecycle: .active, roomState: .ready, isConfidential: false)
    }

    private func describe(_ entry: ChannelListEntry) -> String {
        switch entry {
        case .uncategorisedHeader: "uncategorised"
        case let .categoryHeader(_, title): "header:" + title
        case let .channel(channel): "#" + channel.name
        }
    }

    private func shape(_ entry: ChannelListEntry) -> String {
        switch entry {
        case .uncategorisedHeader: "uncategorised"
        case .categoryHeader: "header"
        case .channel: "channel"
        }
    }
}
