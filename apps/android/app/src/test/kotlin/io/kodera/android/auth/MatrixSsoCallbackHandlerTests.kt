package io.kodera.android.auth

import android.content.pm.verify.domain.DomainVerificationUserState
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MatrixClientException
import io.kodera.android.client.MatrixRoomClient
import io.kodera.android.client.SignInConfiguration
import io.kodera.android.domain.LoopbackPolicy
import org.junit.Assert.*
import org.junit.Test

class MatrixSsoCallbackHandlerTests {
    @Test fun onlyVerifiedAndEnabledDomainsPassOnAndroid12AndLater() {
        for (state in listOf(null, DomainVerificationUserState.DOMAIN_STATE_NONE,
            DomainVerificationUserState.DOMAIN_STATE_SELECTED, DomainVerificationUserState.DOMAIN_STATE_VERIFIED)) {
            for (enabled in listOf(false, true)) {
                assertEquals(enabled && state == DomainVerificationUserState.DOMAIN_STATE_VERIFIED,
                    admitsVerifiedMatrixSsoDomain(state, enabled))
            }
        }
    }

    @Test fun onlyTheVerifiedDefaultReceiverCanOpenTheTab() {
        data class Handler(val verified: Boolean, val pkg: String?, val activity: String?)
        val receiver = "net.openid.appauth.RedirectUriReceiverActivity"
        for (handler in listOf(
            Handler(true, "io.kodera.app", receiver),
            Handler(false, "io.kodera.app", receiver),
            Handler(true, "android", "com.android.internal.app.ResolverActivity"),
            Handler(true, "other.app", receiver),
            Handler(true, "browser.app", "BrowserActivity"),
            Handler(true, "io.kodera.app", "OtherActivity"),
            Handler(true, null, null),
        )) {
            var tabs = 0
            val callback = MatrixRoomClient.DEFAULT_SSO_CALLBACK_URI + "?state=0123456789abcdef"
            val guard = MatrixSsoCallbackGuard { actual ->
                assertEquals(callback, actual)
                admitsMatrixSsoHandler(handler.verified, "io.kodera.app", handler.pkg, handler.activity)
            }
            val expected = handler == Handler(true, "io.kodera.app", receiver)
            if (expected) guard.beforeBrowser(callback, LoopbackPolicy.REFUSE) { tabs++ }
            else {
                val error = assertThrows(MatrixClientException::class.java) {
                    guard.beforeBrowser(callback, LoopbackPolicy.REFUSE) { tabs++ }
                }
                assertEquals(MatrixClientError.SSO_CALLBACK_UNAVAILABLE, error.reason)
            }
            assertEquals(handler.toString(), if (expected) 1 else 0, tabs)
        }
    }

    @Test fun onlyThePrivateDebugCallbackBypassesDeviceVerification() {
        var checks = 0
        var tabs = 0
        val guard = MatrixSsoCallbackGuard { checks++; false }
        val privateCallback = SignInConfiguration.REDIRECT_URI + "?state=development"
        guard.beforeBrowser(privateCallback, LoopbackPolicy.ADMIT_FOR_DEVELOPMENT) { tabs++ }
        assertEquals(0, checks)
        assertThrows(MatrixClientException::class.java) {
            guard.beforeBrowser(privateCallback, LoopbackPolicy.REFUSE) { tabs++ }
        }
        assertThrows(MatrixClientException::class.java) {
            guard.beforeBrowser(MatrixRoomClient.DEFAULT_SSO_CALLBACK_URI, LoopbackPolicy.ADMIT_FOR_DEVELOPMENT) { tabs++ }
        }
        assertEquals(2, checks)
        assertEquals(1, tabs)
    }
}
