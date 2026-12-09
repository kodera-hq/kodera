package io.kodera.android

import io.kodera.android.client.MatrixRoomClient
import io.kodera.android.client.MatrixClientException
import io.kodera.android.client.SignInConfiguration
import io.kodera.android.auth.AppAuthChecks
import io.kodera.android.auth.ConnectionPolicy
import io.kodera.android.auth.url
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.entry.BuildValues
import io.kodera.android.entry.DeploymentConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * Runs against the release source set only (`testReleaseUnitTest`): a release build never admits
 * plain-HTTP loopback and carries no development issuer, whatever local.properties says.
 */
class DevelopmentBuildReleaseTests {
    @Test fun testAReleaseBuildRefusesLoopbackAndHasNoDevelopmentIssuer() {
        assertEquals(LoopbackPolicy.REFUSE, DevelopmentBuild.loopback)
        assertEquals("", DevelopmentBuild.developmentIssuer)
        assertFalse(AppAuthChecks.skipIssuerHttpsCheck(DevelopmentBuild.loopback))
        assertFalse(ConnectionPolicy.admits("http", "localhost:8080", DevelopmentBuild.loopback))
    }

    @Test fun testAReleaseBuildCannotSelectOrConsumeThePrivateSchemeForConversationSignIn() {
        assertEquals(MatrixRoomClient.DEFAULT_SSO_CALLBACK_URI, DevelopmentBuild.matrixSsoCallbackUri)
        val state = "release_state_0123456789abcdef"
        assertThrows(MatrixClientException::class.java) {
            MatrixRoomClient.buildSsoRedirectRequest(url("https", "chat.kodera.test"),
                SignInConfiguration.REDIRECT_URI, state, DevelopmentBuild.loopback)
        }
        assertThrows(MatrixClientException::class.java) {
            MatrixRoomClient.consumeSsoCallbackUri(SignInConfiguration.REDIRECT_URI + "?state=$state&loginToken=grant",
                state, DevelopmentBuild.loopback)
        }
        val request = MatrixRoomClient.buildSsoRedirectRequest(url("https", "chat.kodera.test"),
            DevelopmentBuild.matrixSsoCallbackUri, state, DevelopmentBuild.loopback)
        AppAuthChecks.checkMatrixSsoRequest(request, DevelopmentBuild.loopback)
        assertThrows(MatrixClientException::class.java) {
            AppAuthChecks.checkMatrixSsoRequest(request.copy(callbackUri =
                SignInConfiguration.REDIRECT_URI + "?state=$state"), DevelopmentBuild.loopback)
        }
    }

    @Test fun testTheVerifiedAndroidFilterDoesNotClaimTheWebSignInCallback() {
        val document = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val data = document.getElementsByTagName("data")
        val android = url("http", "schemas.android.com") + "/apk/res/android"
        val httpsLinks = (0 until data.length).map { data.item(it) as Element }
            .filter { it.getAttributeNS(android, "scheme") == "https" }
        assertEquals(1, httpsLinks.size)
        val link = httpsLinks.single()
        val filter = link.parentNode as Element
        assertEquals("true", filter.getAttributeNS(android, "autoVerify"))
        assertFalse(link.hasAttributeNS(android, "pathPrefix"))
        assertFalse(link.hasAttributeNS(android, "pathPattern"))
        fun matches(value: String): Boolean {
            val uri = URI(value)
            return uri.scheme == link.getAttributeNS(android, "scheme") &&
                uri.host == link.getAttributeNS(android, "host") &&
                uri.rawPath == link.getAttributeNS(android, "path")
        }
        assertEquals("/espace/callback/android", link.getAttributeNS(android, "path"))
        assertEquals(true, matches(DevelopmentBuild.matrixSsoCallbackUri))
        assertFalse(matches(url("https", "app.kodera.io") + "/espace/callback?state=web&loginToken=web-grant"))
    }

    @Test fun testAReleaseBuildGivenLoopbackValuesIsUnconfigured() {
        val local = url("http", "localhost:8080")
        val deployment = DeploymentConfiguration.read(BuildValues(url("http", "localhost:8000"), local, "app-client",
            "true", "$local/realms/kodera-dev", url("http", "localhost:5173")))
        assertNull(deployment.signIn)
        assertNull(deployment.discovery)
        assertNull(deployment.coreApiOrigin)
        assertNull(deployment.developmentIssuer)
        assertNull(deployment.consoleOrigin)
    }

    /** The same reading is not vacuous: HTTPS values configure a release build. */
    @Test fun testAReleaseBuildGivenHttpsValuesIsConfigured() {
        val deployment = DeploymentConfiguration.read(BuildValues(url("https", "core.kodera.test"),
            url("https", "id.kodera.test"), "app-client", "", "", url("https", "console.kodera.test")))
        assertNotNull(deployment.signIn)
        assertNotNull(deployment.coreApiOrigin)
        assertEquals(listOf("openid"), deployment.signIn?.scopes)
        assertEquals(url("https", "console.kodera.test"), deployment.consoleOrigin)
    }

    /** A release build refuses a plain-HTTP Console origin, loopback or not, and an unset one offers none. */
    @Test fun testAReleaseBuildRefusesAnHttpConsoleOrigin() {
        val values = { console: String -> BuildValues(url("https", "core.kodera.test"), url("https", "id.kodera.test"),
            "app-client", "", "", console) }
        for (console in listOf(url("http", "localhost:5173"), url("http", "console.kodera.test"), "")) {
            val deployment = DeploymentConfiguration.read(values(console))
            assertNotNull(console, deployment.signIn)
            assertNull(console, deployment.consoleOrigin)
        }
    }
}
