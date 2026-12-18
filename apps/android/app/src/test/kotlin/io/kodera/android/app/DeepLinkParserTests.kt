package io.kodera.android.app

import org.junit.Assert.*
import org.junit.Test

class DeepLinkParserTests {
    private val hosts = setOf("app.kodera.io")
    private val channel = "01943f15-1111-7222-8333-123456789abc"
    private val path = "/samourai/workspace/$channel"
    private val specPath = "/samourai/workspace/channels/$channel"
    private fun url(scheme: String = "https", authority: String = "app.kodera.io",
                    path: String = this.path, suffix: String = "") = "$scheme://$authority$path$suffix"
    private fun parse(value: String) = DeepLinkParser.parse(value, hosts)

    @Test fun channelAndJoinAreTypedTargets() {
        assertEquals(DeepLinkTarget.Channel("samourai", channel, null), parse(url()))
        assertEquals(DeepLinkTarget.Channel("samourai", channel, null), parse(url(path = specPath)))
        assertEquals(DeepLinkTarget.Channel("samourai", channel, null), parse(url(authority = "app.kodera.io:443")))
        assertEquals(DeepLinkTarget.JoinWorkspace("samourai"), parse(url(path = "/join/samourai")))
    }

    @Test fun hostAdmissionAlwaysComesFromTheCaller() {
        assertNull(DeepLinkParser.parse(url(), emptySet()))
        assertNull(parse(url(authority = "another.example")))
        assertEquals(DeepLinkTarget.Channel("samourai", channel, null),
            DeepLinkParser.parse(url(authority = "another.example"), setOf("another.example")))
    }

    @Test fun boundedMatrixEventIdsDecodeWithoutChangingTheirMeaning() {
        val event = "\$abc_-.:server.example/+="
        assertEquals(DeepLinkTarget.Channel("samourai", channel, event),
            parse(url(suffix = "?event=%24abc_-.%3Aserver.example%2F%2B%3D")))
        assertEquals(DeepLinkTarget.Channel("samourai", channel, "\$abc"), parse(url(suffix = "?event=\$abc")))
        assertNotNull(parse(url(suffix = "?event=%24" + "a".repeat(254))))
        assertNull(parse(url(suffix = "?event=%24" + "a".repeat(255))))
    }

    @Test fun schemesCredentialsPortsAndHostConfusionAreRefused() {
        listOf(
            url(scheme = "kodera"), url(scheme = "http"), url(scheme = "javascript"),
            url(authority = "user@app.kodera.io"), url(authority = "user:pass@app.kodera.io"),
            url(authority = "app.kodera.io@evil.example"), url(authority = "app.kodera.io.evil.example"),
            url(authority = "app.kodera.io:444"), url(authority = "app.kodera.io:80"),
            url(authority = "app.kodera.io:"), url(authority = "app.kodera.io:0443"),
            url(authority = "app.kodera.io."), url(authority = "*.kodera.io"),
        ).forEach { assertNull(it, parse(it)) }
    }

    @Test fun traversalEncodedSeparatorsAndCallbackCollisionAreRefused() {
        listOf(
            "/samourai/../samourai/workspace/channels/$channel",
            "/samourai/%2e%2e/workspace/channels/$channel",
            "/%2E%2E/workspace/channels/$channel", "/./samourai/workspace/channels/$channel",
            "/%252e%252e/workspace/channels/$channel", "/samourai%2Fworkspace/channels/$channel",
            "/samourai\\workspace/channels/$channel", "/espace/callback/android",
            "/espace/callback/android/extra", "/espace/callback/samourai", "//espace/callback/android",
            "/samourai//workspace/$channel", "/samourai/workspace//channels/$channel",
        ).forEach { assertNull(it, parse(url(path = it))) }
    }

    @Test fun uuidAndSlugMustAlreadyBeCanonical() {
        listOf("00000000-0000-0000-0000-000000000000", "1-1-1-1-1", channel.uppercase(),
            channel.replace("-", ""), channel.dropLast(1), "deadbeef", "abcd-abcd").forEach {
            for (middle in listOf("", "channels/")) {
                assertNull(it, parse(url(path = "/samourai/workspace/$middle$it")))
            }
        }
        assertNull(parse(url(path = "/samourai/workspace/channels/not-a-uuid")))
        listOf("bad", "a".repeat(21), "Samourai", "-samourai", "samourai-", "sam_urai", "sam%6furai").forEach {
            assertNull(it, parse(url(path = "/$it/workspace/channels/$channel")))
            assertNull(it, parse(url(path = "/$it/workspace/$channel")))
            assertNull(it, parse(url(path = "/$it/workspace/settings")))
            assertNull(it, parse(url(path = "/join/$it")))
        }
        assertNotNull(parse(url(path = "/abcde/workspace/channels/$channel")))
        assertNotNull(parse(url(path = "/${"a".repeat(20)}/workspace/channels/$channel")))
    }

    @Test fun controlsOversizedUrlsAndMalformedEncodingAreRefused() {
        listOf("\n", "\r", "\t", "\u0000", "\u007f", "\u202e").forEach {
            assertNull(parse(url() + it))
            assertNull(parse(url(suffix = "?event=%24abc$it")))
        }
        assertNull(parse(url() + "a".repeat(2049)))
        assertNull(parse(url(suffix = "?event=%24abc%0a")))
        assertNull(parse(url(suffix = "?event=%24abc%")))
        assertNull(parse(url(suffix = "?event=%24abc%FF")))
        assertNull(parse(""))
    }

    @Test fun queryAndFragmentGrammarCannotCarryOtherActions() {
        listOf("?event=abc", "?event=", "?event=%24", "?event=%24bad%20event", "?event=%24bad+event",
            "?event=%24bad%26event", "?event=%24bad%23event", "?event=%24bad%3Fevent",
            "?event=%24one&event=%24two", "?event=%24one&issuer=other", "?issuer=other", "?", "#fragment",
            "?%65vent=%24one", "?ev%65nt=%24one", "?event=%24one#fragment").forEach { suffix ->
            for (route in listOf(path, specPath)) assertNull(suffix, parse(url(path = route, suffix = suffix)))
        }
        assertNull(parse(url(path = "/join/samourai", suffix = "?event=%24one")))
    }

    @Test fun cleanAdmittedHostRoutesOutsideMobileGrammarAreUnsupported() {
        listOf("/", "$path/extra", "/invitations/accept/abc",
            "/spaces/foo", "/join/samourai/", "/join/samourai/extra").forEach {
            assertEquals(it, DeepLinkOutcome.Unsupported, parse(url(path = it)))
        }
        assertNull(parse(url(path = "/join/samourai", suffix = "#fragment")))
    }

    @Test fun productionInviteDeepLinksParseWorkspaceAndOrganisationInvitations() {
        assertEquals(DeepLinkTarget.WorkspaceInvite("invite-code"), parse(url(path = "/join#invite-code")))
        assertEquals(DeepLinkTarget.WorkspaceInvite("invite-code"), parse(url(path = "/invite/invite-code")))
        val validToken = "a".repeat(32)
        assertEquals(
            DeepLinkTarget.OrgInvitation(channel, "samourai", validToken),
            parse(url(path = "/invitations/accept/$channel/samourai#$validToken")),
        )
        // Query-string ?token= must be refused so invitation secrets stay fragment-only.
        assertNull(parse(url(path = "/invitations/accept/$channel/samourai?token=$validToken")))
        assertNull(parse(url(path = "/invitations/accept/$channel/samourai#short")))
    }

    @Test fun cleanWebWorkspaceSectionsAreUnsupportedRatherThanInvalidChannels() {
        for (section in listOf("settings", "members", "docs", "channels", "people", "billing", "my-settings",
            "s".repeat(32))) {
            assertEquals(section, DeepLinkOutcome.Unsupported, parse(url(path = "/samourai/workspace/$section")))
        }
        for (section in listOf("", "Settings", "-settings", "settings-", "settings_", "settings1", "s".repeat(33))) {
            assertNull(section, parse(url(path = "/samourai/workspace/$section")))
        }
    }

    @Test fun hostileTraitsAreRejectedEvenOnUnsupportedRoutes() {
        for (route in listOf(path, specPath, "/invitations/accept/abc", "/samourai/workspace/settings")) {
            assertNull(parse(url(authority = "app.kodera.io:", path = route)))
            assertNull(parse(url(authority = "app.kodera.io:444", path = route)))
            assertNull(parse(url(authority = "user@app.kodera.io", path = route)))
            assertNull(parse(url(authority = "unknown.example", path = route)))
            assertNull(parse(url(scheme = "http", path = route)))
            assertNull(parse(url(path = route, suffix = "?value=%0a")))
            assertNull(parse(url(path = route, suffix = "?value=%5c")))
            for (encoded in listOf("%E2%80%AE", "%C3%A9", "%FF", "%C0%AF", "%7F")) {
                assertNull(encoded, parse(url(path = route, suffix = "?value=$encoded")))
            }
        }
        for (route in listOf(path, specPath)) {
            assertNull(parse(url(path = route, suffix = "#fragment")))
        }
    }

    @Test fun bothChannelShapesCarryTheSameEventTarget() {
        for (route in listOf(path, specPath)) {
            assertEquals(DeepLinkTarget.Channel("samourai", channel, "\$event"),
                parse(url(path = route, suffix = "?event=%24event")))
        }
    }
}
