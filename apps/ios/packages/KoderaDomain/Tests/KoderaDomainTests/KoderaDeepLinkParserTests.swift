import XCTest
@testable import KoderaDomain

final class KoderaDeepLinkParserTests: XCTestCase {
    private let hosts: Set<String> = ["app.kodera.test", "community.kodera.test"]
    private let channel = "0192f3a4-5b6c-7d8e-9f01-23456789abd0"
    private var path: String { "/atelier/workspace/" + channel }

    func testSupportedNavigationGrammar() {
        let cases: [(String, DeepLinkTarget)] = [
            ("https://app.kodera.test/atelier/workspace/channels/" + channel,
             .channel(organisationSlug: "atelier", channelId: channel, eventId: nil)),
            ("https://app.kodera.test/atelier/workspace/channels/" + channel + "?event=%24legacy",
             .channel(organisationSlug: "atelier", channelId: channel, eventId: "$legacy")),
            ("https://app.kodera.test" + path, .channel(organisationSlug: "atelier", channelId: channel, eventId: nil)),
            ("https://COMMUNITY.kodera.test:443" + path + "?event=%24abc_123-xy:example.test",
             .channel(organisationSlug: "atelier", channelId: channel, eventId: "$abc_123-xy:example.test")),
            ("https://app.kodera.test" + path + "?event=$abc+/=", .channel(organisationSlug: "atelier", channelId: channel, eventId: "$abc+/=")),
            ("https://app.kodera.test/join/atelier", .joinWorkspace(organisationSlug: "atelier")),
            ("https://community.kodera.test/join/team-123", .joinWorkspace(organisationSlug: "team-123")),
        ]
        for (input, expected) in cases {
            XCTAssertEqual(KoderaDeepLinkParser.parse(input, allowedHosts: hosts), .target(expected), input)
        }
        XCTAssertNil(KoderaDeepLinkParser.parse(cases[0].0, allowedHosts: []))
        XCTAssertEqual(KoderaDeepLinkParser.parse(cases[0].0, allowedHosts: ["APP.KODERA.TEST"]), .target(cases[0].1))
    }

    func testHostileAuthoritiesAndCallbackCollisionsAreRejected() {
        let inputs = [
            "http://app.kodera.test" + path, "kodera://app.kodera.test" + path,
            "javascript:alert(1)", "file:///join/atelier", "//app.kodera.test" + path,
            "https://%61pp.kodera.test" + path,
            "https://unknown.kodera.test" + path, "https://app.kodera.test.evil.test" + path,
            "https://user@app.kodera.test" + path, "https://user:pass@app.kodera.test" + path,
            "https://@app.kodera.test" + path, "https://app.kodera.test:/join/atelier",
            "https://app.kodera.test:0443" + path, "https://app.kodera.test:444" + path,
            "https://app.kodera.test./join/atelier", "https://app.kodera.test/espace/callback/ios",
            "https://app.kodera.test" + path + "#event", "https://app.kodera.test\\evil.test" + path,
            "https://app.kodera.test" + path + "\n", "https://app.kodera.test" + path + "?event=%24abc%0A",
            "https://app.kodera.test" + path + String(repeating: "a", count: 2049),
        ]
        for input in inputs { XCTAssertNil(KoderaDeepLinkParser.parse(input, allowedHosts: hosts), input) }
    }

    func testOnlyCanonicalPathsSlugsAndNonNilUUIDsAreAccepted() {
        let paths = [
            "/atelier/../atelier/workspace/channels/" + channel,
            "/%2e%2e/atelier/workspace/channels/" + channel,
            "/atelier/workspace/../channels/" + channel,
            "/atelier/workspace/channels/%252e%252e", "/atelier/workspace/channels/%2e%2e",
            "/atelier/workspace/channels/00000000-0000-0000-0000-000000000000",
            "/atelier/workspace/channels/not-a-uuid", "/atelier/workspace/channels/" + channel.uppercased(),
            path + "/", "/atelier/./workspace/" + channel, "/atelier//workspace/channels/" + channel,
            "/%61telier/workspace/channels/" + channel, "/join/ATELIER", "/join/-atelier",
            "/join/atel_ier", "/join/abcd", "/join/" + String(repeating: "a", count: 21),
            "/join/atelier/", "/join/atelier?event=$abc",
        ]
        for path in paths {
            XCTAssertNil(KoderaDeepLinkParser.parse("https://app.kodera.test" + path, allowedHosts: hosts), path)
        }
    }

    func testCleanAdmittedHostRoutesOutsideMobileGrammarAreUnsupported() {
        for path in [
            "/invitations/accept/abc",
            "/spaces/foo",
            "/atelier/workspace/" + channel + "/extra",
            "/",
        ] {
            XCTAssertEqual(KoderaDeepLinkParser.parse("https://app.kodera.test" + path, allowedHosts: hosts), .unsupported, path)
            XCTAssertNil(KoderaDeepLinkParser.parse("https://unknown.kodera.test" + path, allowedHosts: hosts), path)
        }
        // Fragments on matched channel or join routes remain rejected.
        XCTAssertNil(KoderaDeepLinkParser.parse("https://app.kodera.test/atelier/workspace/" + channel + "#frag", allowedHosts: hosts))
        XCTAssertNil(KoderaDeepLinkParser.parse("https://app.kodera.test/join/atelier#frag", allowedHosts: hosts))
    }

    func testInviteDeepLinksRequireFragmentSecretsAndRejectQueryTokens() {
        let code = "AbCdEf123456_xyz"
        XCTAssertEqual(
            KoderaDeepLinkParser.parse("https://app.kodera.test/join#" + code, allowedHosts: hosts),
            .target(.workspaceInvite(code: code))
        )
        let orgToken = "inv1_" + String(repeating: "a", count: 40)
        XCTAssertEqual(
            KoderaDeepLinkParser.parse(
                "https://app.kodera.test/invitations/accept/" + channel + "/atelier#" + orgToken,
                allowedHosts: hosts
            ),
            .target(.organisationInvite(organisationId: channel, organisationSlug: "atelier", token: orgToken))
        )
        // Reject query-string tokens, missing fragments, too-short secrets, percent-encoded fragments, or invalid IDs.
        let rejected = [
            "https://app.kodera.test/join?code=" + code,
            "https://app.kodera.test/join?code=" + code + "#" + code,
            "https://app.kodera.test/join",
            "https://app.kodera.test/join#short",
            "https://app.kodera.test/join#bad%20code",
            "https://app.kodera.test/invitations/accept/" + channel + "/atelier?token=" + orgToken,
            "https://app.kodera.test/invitations/accept/" + channel + "/atelier?token=" + orgToken + "#" + orgToken,
            "https://app.kodera.test/invitations/accept/" + channel + "/atelier",
            "https://app.kodera.test/invitations/accept/" + channel + "/atelier#too-short",
            "https://app.kodera.test/invitations/accept/00000000-0000-0000-0000-000000000000/atelier#" + orgToken,
        ]
        for input in rejected {
            XCTAssertNil(KoderaDeepLinkParser.parse(input, allowedHosts: hosts), input)
        }
    }

    func testEventIdentifiersAreBoundedAndUnambiguous() {
        let queries = [
            "?%65vent=%24abc", "?event=abc", "?event=$", "?event=", "?event", "?event=%24has%20space",
            "?event=%24abc%3Cscript%3E", "?event=%24abc%7F", "?event=%24abc%00",
            "?event=%24abc%26extra", "?event=$abc&event=$def", "?event=$abc&issuer=other",
            "?unknown=value", "?", "?event=$" + String(repeating: "a", count: 255),
        ]
        for query in queries {
            XCTAssertNil(KoderaDeepLinkParser.parse("https://app.kodera.test" + path + query, allowedHosts: hosts), query)
        }
        let event = "$" + String(repeating: "a", count: 254)
        XCTAssertEqual(KoderaDeepLinkParser.parse("https://app.kodera.test" + path + "?event=" + event, allowedHosts: hosts),
                       .target(.channel(organisationSlug: "atelier", channelId: channel, eventId: event)))
    }
}
