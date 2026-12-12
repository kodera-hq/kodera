package io.kodera.android.auth

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.verify.domain.DomainVerificationManager
import android.content.pm.verify.domain.DomainVerificationUserState
import android.net.Uri
import android.os.Build
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MatrixClientException
import io.kodera.android.client.SignInConfiguration
import io.kodera.android.domain.LoopbackPolicy

/** Inspects the device's handler for the exact, already validated callback URL. */
internal fun interface MatrixSsoCallbackHandler {
    fun isAvailable(callbackUri: String): Boolean
}

internal class AndroidMatrixSsoCallbackHandler(private val context: Context) : MatrixSsoCallbackHandler {
    override fun isAvailable(callbackUri: String): Boolean = try {
        val uri = Uri.parse(callbackUri)
        val domainVerified = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val state = context.getSystemService(DomainVerificationManager::class.java)
                ?.getDomainVerificationUserState(context.packageName)
            admitsVerifiedMatrixSsoDomain(state?.hostToStateMap?.get(uri.host), state?.isLinkHandlingAllowed == true)
        } else true
        @Suppress("DEPRECATION")
        val receiver = context.packageManager.resolveActivity(
            Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE),
            PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo
        admitsMatrixSsoHandler(domainVerified, context.packageName, receiver?.packageName, receiver?.name)
    } catch (_: Exception) {
        false
    }
}

/** User selection alone does not establish certificate ownership. Disabled links also fail closed. */
internal fun admitsVerifiedMatrixSsoDomain(state: Int?, linkHandlingAllowed: Boolean): Boolean =
    linkHandlingAllowed && state == DomainVerificationUserState.DOMAIN_STATE_VERIFIED

/** A chooser, browser, other package or different receiver cannot receive the bearer grant. */
internal fun admitsMatrixSsoHandler(
    domainVerified: Boolean, packageName: String, resolvedPackage: String?, resolvedActivity: String?,
): Boolean = domainVerified && resolvedPackage == packageName &&
    resolvedActivity == "net.openid.appauth.RedirectUriReceiverActivity"

/** No browser work runs until admission succeeds. Only the debug private scheme bypasses it. */
internal class MatrixSsoCallbackGuard(private val handler: MatrixSsoCallbackHandler) {
    /**
     * Whether the browser step may open for [callbackUri]: the debug private scheme, or a verified handler.
     * The Matrix session exchange asks this before it offers its interactive fallback at all.
     */
    fun admits(callbackUri: String, loopback: LoopbackPolicy): Boolean {
        val privateDevelopmentCallback = loopback.admitsLoopback &&
            callbackUri.substringBefore('?') == SignInConfiguration.REDIRECT_URI
        return privateDevelopmentCallback || handler.isAvailable(callbackUri)
    }

    fun <T> beforeBrowser(callbackUri: String, loopback: LoopbackPolicy, openBrowser: () -> T): T {
        if (!admits(callbackUri, loopback)) throw MatrixClientException(MatrixClientError.SSO_CALLBACK_UNAVAILABLE)
        return openBrowser()
    }
}
