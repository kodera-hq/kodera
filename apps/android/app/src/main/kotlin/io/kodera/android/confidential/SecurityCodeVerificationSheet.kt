package io.kodera.android.confidential

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.SecureFlagPolicy
import io.kodera.android.BuildConfig
import io.kodera.android.R
import io.kodera.android.client.confidential.ConfidentialDeviceTrustState
import io.kodera.android.client.confidential.ConfidentialRoomDeviceInfo
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonSize
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KCard
import io.kodera.android.ui.kit.KIcon
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KIconSize
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

/**
 * Screenshot-protected (`SecureFlagPolicy.SecureOn` / `FLAG_SECURE`) sheet displaying own and peer
 * 8x4 cross-signing security codes in tabular monospace groups with local trust pinning actions.
 *
 * Security invariants:
 * - Strictly gated behind `BuildConfig.DEBUG && featureGate.isEnabled`.
 * - Enforces `SecureFlagPolicy.SecureOn` on `ModalBottomSheetProperties`.
 * - Never logs any security code or key material.
 * - "Mark as verified" is enabled ONLY when live local verification is `SIGNED` and matches roster.
 */
@Composable
fun SecurityCodeVerificationSheet(
    ownDeviceId: String,
    ownSecurityCode: String?,
    peerDevice: ConfidentialRoomDeviceInfo?,
    isBusy: Boolean,
    isFeatureEnabled: Boolean,
    onPublishOwnBundle: () -> Unit,
    onMarkVerified: (deviceId: String, expectedMasterKeyBase64: String) -> Unit,
    onRemoveVerification: (String) -> Unit,
    onDismissRequest: () -> Unit,
) {
    if (!BuildConfig.DEBUG || !isFeatureEnabled) return
    val palette = LocalKoderaPalette.current

    KSheet(
        onDismissRequest = onDismissRequest,
        modifier = Modifier.testTag("security-code-sheet"),
        title = stringResource(R.string.confidential_security_code_title),
        subtitle = stringResource(R.string.confidential_security_code_subtitle),
        skipPartiallyExpanded = true,
        securePolicy = SecureFlagPolicy.SecureOn,
    ) {
        Text(
            text = stringResource(R.string.confidential_security_code_instructions),
            style = NativeTypography.mobile.bodyCompact,
            color = palette.ink2,
        )

        // Own device 8x4 security code
        KCard(modifier = Modifier.fillMaxWidth().testTag("security-code-own-card")) {
            Text(
                text = stringResource(R.string.confidential_security_code_own_heading),
                style = NativeTypography.mobile.headline,
                color = palette.ink,
            )
            Text(
                text = ownDeviceId,
                style = NativeTypography.mobile.caption,
                color = palette.ink3,
            )
            if (ownSecurityCode != null) {
                SecurityCodeGrid(
                    code = ownSecurityCode,
                    contentDescriptionPrefix = stringResource(R.string.confidential_security_code_own_a11y),
                    modifier = Modifier.fillMaxWidth().testTag("security-code-own-grid"),
                )
            } else {
                Text(
                    text = stringResource(R.string.confidential_security_code_own_missing),
                    style = NativeTypography.mobile.bodyCompact,
                    color = palette.ink2,
                )
                KButton(
                    label = stringResource(R.string.confidential_publish_bundle_action),
                    onClick = onPublishOwnBundle,
                    variant = KButtonVariant.Primary,
                    size = KButtonSize.Md,
                    loading = isBusy,
                    enabled = !isBusy,
                    fullWidth = true,
                    modifier = Modifier.testTag("confidential-publish-bundle-button"),
                )
            }
        }

        // Peer device 8x4 security code & trust actions
        if (peerDevice != null && !peerDevice.isOwn) {
            KCard(modifier = Modifier.fillMaxWidth().testTag("security-code-peer-card")) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.confidential_security_code_peer_heading, peerDevice.deviceId.take(8)),
                        style = NativeTypography.mobile.headline,
                        color = palette.ink,
                    )
                    DeviceTrustBadge(trustState = peerDevice.trustState)
                }
                Text(
                    text = peerDevice.deviceId,
                    style = NativeTypography.mobile.caption,
                    color = palette.ink3,
                )

                when (peerDevice.trustState) {
                    ConfidentialDeviceTrustState.KEY_CHANGED -> {
                        KBanner(
                            message = stringResource(R.string.confidential_trust_key_changed_warning),
                            tone = KBannerTone.Warn,
                            modifier = Modifier.fillMaxWidth().testTag("security-code-key-changed-warning"),
                        )
                    }
                    ConfidentialDeviceTrustState.INVALID -> {
                        KBanner(
                            message = stringResource(R.string.confidential_trust_invalid_warning),
                            tone = KBannerTone.Error,
                            modifier = Modifier.fillMaxWidth().testTag("security-code-invalid-warning"),
                        )
                    }
                    ConfidentialDeviceTrustState.MISSING -> {
                        KBanner(
                            message = stringResource(R.string.confidential_trust_missing_notice),
                            tone = KBannerTone.Info,
                            modifier = Modifier.fillMaxWidth().testTag("security-code-missing-notice"),
                        )
                    }
                    ConfidentialDeviceTrustState.VERIFIED,
                    ConfidentialDeviceTrustState.UNVERIFIED_SIGNED -> Unit
                }

                val peerCode = peerDevice.securityCode
                if (peerCode != null && peerDevice.trustState != ConfidentialDeviceTrustState.INVALID) {
                    SecurityCodeGrid(
                        code = peerCode,
                        contentDescriptionPrefix = stringResource(R.string.confidential_security_code_peer_a11y),
                        modifier = Modifier.fillMaxWidth().testTag("security-code-peer-grid"),
                    )
                }

                val expectedMasterKey = peerDevice.masterKey
                if (peerDevice.canPin && expectedMasterKey != null) {
                    KButton(
                        label = stringResource(R.string.confidential_mark_verified_action),
                        onClick = { onMarkVerified(peerDevice.deviceId, expectedMasterKey) },
                        variant = KButtonVariant.Primary,
                        size = KButtonSize.Md,
                        loading = isBusy,
                        enabled = !isBusy,
                        fullWidth = true,
                        modifier = Modifier.testTag("security-code-mark-verified"),
                    )
                }
                if (peerDevice.isPinned) {
                    KButton(
                        label = stringResource(R.string.confidential_remove_verification_action),
                        onClick = { onRemoveVerification(peerDevice.deviceId) },
                        variant = KButtonVariant.Secondary,
                        size = KButtonSize.Md,
                        enabled = !isBusy,
                        fullWidth = true,
                        modifier = Modifier.testTag("security-code-remove-verified"),
                    )
                }
            }
        }
    }
}

@Composable
internal fun SecurityCodeGrid(
    code: String,
    contentDescriptionPrefix: String,
    modifier: Modifier = Modifier,
) {
    val palette = LocalKoderaPalette.current
    val groups = code.trim().split(' ').filter { it.isNotEmpty() }
    val spoken = "$contentDescriptionPrefix: ${groups.joinToString(", ")}"
    val tabularMono = NativeTypography.mobile.mono.copy(fontFeatureSettings = "tnum")

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(KoderaTokens.Radius.md))
            .background(palette.sunken)
            .padding(KoderaTokens.Space.s3)
            .semantics(mergeDescendants = true) {
                contentDescription = spoken
            },
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        groups.chunked(4).forEach { rowGroups ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                rowGroups.forEach { group ->
                    Text(
                        text = group,
                        style = tabularMono,
                        color = palette.ink,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
internal fun DeviceTrustBadge(
    trustState: ConfidentialDeviceTrustState,
    modifier: Modifier = Modifier,
) {
    val palette = LocalKoderaPalette.current
    val (labelRes, icon, container, content) = when (trustState) {
        ConfidentialDeviceTrustState.VERIFIED ->
            Quad(R.string.confidential_device_status_verified, KIconName.Check, palette.okSoft, palette.okInk)
        ConfidentialDeviceTrustState.KEY_CHANGED ->
            Quad(R.string.confidential_device_status_key_changed, KIconName.Warning, palette.warnSoft, palette.warnInk)
        ConfidentialDeviceTrustState.UNVERIFIED_SIGNED ->
            Quad(R.string.confidential_device_status_unverified, KIconName.Lock, palette.warnSoft, palette.warnInk)
        ConfidentialDeviceTrustState.INVALID ->
            Quad(R.string.confidential_device_status_invalid, KIconName.Warning, palette.badSoft, palette.badInk)
        ConfidentialDeviceTrustState.MISSING ->
            Quad(R.string.confidential_device_status_missing, KIconName.Info, palette.muted, palette.ink2)
    }
    Row(
        modifier = modifier
            .background(container, CircleShape)
            .padding(horizontal = KoderaTokens.Space.s2, vertical = KoderaTokens.Space.s1),
        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KIcon(icon = icon, contentDescription = null, size = KIconSize.Sm, tint = content)
        Text(
            text = stringResource(labelRes),
            style = NativeTypography.mobile.caption,
            color = content,
            maxLines = 1,
        )
    }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

@StringRes
internal fun deviceActionNoticeRes(notice: ConfidentialDeviceActionNotice): Int = when (notice) {
    ConfidentialDeviceActionNotice.DEVICE_ADDED -> R.string.confidential_notice_device_added
    ConfidentialDeviceActionNotice.DEVICE_REMOVED -> R.string.confidential_notice_device_removed
    ConfidentialDeviceActionNotice.DEVICE_RETIRED -> R.string.confidential_notice_device_retired
    ConfidentialDeviceActionNotice.DEVICE_REVOKED -> R.string.confidential_notice_device_revoked
    ConfidentialDeviceActionNotice.ROOM_REKEYED -> R.string.confidential_notice_room_rekeyed
    ConfidentialDeviceActionNotice.BUNDLE_PUBLISHED -> R.string.confidential_notice_bundle_published
    ConfidentialDeviceActionNotice.DEVICE_VERIFIED -> R.string.confidential_notice_device_verified
    ConfidentialDeviceActionNotice.VERIFICATION_REMOVED -> R.string.confidential_notice_verification_removed
}
