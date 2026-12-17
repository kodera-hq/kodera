package io.kodera.android.confidential

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.SecureFlagPolicy
import io.kodera.android.BuildConfig
import io.kodera.android.R
import io.kodera.android.client.confidential.ConfidentialRoomDeviceInfo
import io.kodera.android.client.confidential.ConfidentialRoomDevicesState
import io.kodera.android.client.confidential.ConfidentialRoomFailure
import io.kodera.android.domain.TrustPolicy
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonSize
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KCard
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.kit.KTextField
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

private sealed interface PendingDestructiveDeviceAction {
    data class RemovePeer(val deviceId: String) : PendingDestructiveDeviceAction
    data class RetirePeer(val deviceId: String) : PendingDestructiveDeviceAction
    data class SelfRetire(val deviceId: String) : PendingDestructiveDeviceAction
    data class SelfRevoke(val deviceId: String) : PendingDestructiveDeviceAction
}

/**
 * Room devices & cross-signing verification management sheet (`G-08` + `G-09`), strictly gated
 * behind `BuildConfig.DEBUG && featureGate.isEnabled`.
 */
@Composable
fun ConfidentialDevicesSheet(
    state: ConfidentialRoomDevicesState?,
    rekeyRequired: Boolean,
    canManageDevices: Boolean,
    isBusy: Boolean,
    actionNotice: ConfidentialDeviceActionNotice?,
    actionError: ConfidentialRoomFailure?,
    isFeatureEnabled: Boolean,
    onRefresh: () -> Unit,
    onAddDevice: (String) -> Unit,
    onRemoveDevice: (String) -> Unit,
    onRetireDevice: (String) -> Unit,
    onRevokeDevice: (String) -> Unit,
    onRekeyRoom: () -> Unit,
    onInspectSecurityCode: (ConfidentialRoomDeviceInfo) -> Unit,
    onDismissRequest: () -> Unit,
) {
    if (!BuildConfig.DEBUG || !isFeatureEnabled) return
    val palette = LocalKoderaPalette.current
    var addDeviceIdInput by remember { mutableStateOf("") }
    var pendingDestructive by remember { mutableStateOf<PendingDestructiveDeviceAction?>(null) }

    val effectiveRekeyRequired = rekeyRequired || (state?.rekeyRequired == true)
    val trimmedAddId = addDeviceIdInput.trim()
    val addInputInvalid = trimmedAddId.isNotEmpty() && !TrustPolicy.canonicalNonNilUUID(trimmedAddId)

    KSheet(
        onDismissRequest = onDismissRequest,
        modifier = Modifier.testTag("confidential-devices-sheet"),
        title = stringResource(R.string.confidential_devices_title),
        subtitle = stringResource(R.string.confidential_devices_subtitle),
        skipPartiallyExpanded = true,
        securePolicy = SecureFlagPolicy.SecureOn,
    ) {
        if (actionNotice != null) {
            KBanner(
                message = stringResource(deviceActionNoticeRes(actionNotice)),
                tone = KBannerTone.Info,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("confidential-devices-notice")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (actionError != null) {
            KBanner(
                message = stringResource(deviceFailureMessageRes(actionError)),
                tone = KBannerTone.Error,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("confidential-devices-error")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        if (effectiveRekeyRequired) {
            KBanner(
                message = stringResource(R.string.confidential_rekey_banner),
                tone = KBannerTone.Warn,
                actionLabel = if (canManageDevices) stringResource(R.string.confidential_rekey_action) else null,
                onAction = if (canManageDevices && !isBusy) onRekeyRoom else null,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("confidential-devices-rekey-banner"),
            )
        }

        // Destructive confirmation card (remove/retire/revoke)
        pendingDestructive?.let { action ->
            DestructiveConfirmationCard(
                action = action,
                isBusy = isBusy,
                onConfirm = {
                    pendingDestructive = null
                    when (action) {
                        is PendingDestructiveDeviceAction.RemovePeer -> onRemoveDevice(action.deviceId)
                        is PendingDestructiveDeviceAction.RetirePeer -> onRetireDevice(action.deviceId)
                        is PendingDestructiveDeviceAction.SelfRetire -> onRetireDevice(action.deviceId)
                        is PendingDestructiveDeviceAction.SelfRevoke -> onRevokeDevice(action.deviceId)
                    }
                },
                onCancel = { pendingDestructive = null },
            )
        }

        // Admin admission card (DEC-4: admin-added device by Device ID)
        if (canManageDevices) {
            KCard(modifier = Modifier.fillMaxWidth().testTag("confidential-add-device-card")) {
                Text(
                    text = stringResource(R.string.confidential_add_device_heading),
                    style = NativeTypography.mobile.headline,
                    color = palette.ink,
                )
                Text(
                    text = stringResource(R.string.confidential_add_device_hint),
                    style = NativeTypography.mobile.footnote,
                    color = palette.ink2,
                )
                KTextField(
                    value = addDeviceIdInput,
                    onValueChange = { addDeviceIdInput = it },
                    label = stringResource(R.string.confidential_device_id_label),
                    placeholder = stringResource(R.string.confidential_add_device_placeholder),
                    errorMessage = if (addInputInvalid) stringResource(R.string.confidential_invalid_device_id) else null,
                    clearContentDescription = stringResource(R.string.input_clear),
                    onClear = { addDeviceIdInput = "" },
                    enabled = !isBusy && !effectiveRekeyRequired,
                    modifier = Modifier.fillMaxWidth().testTag("confidential-add-device-input"),
                )
                KButton(
                    label = stringResource(R.string.confidential_add_device_action),
                    onClick = {
                        onAddDevice(trimmedAddId)
                        addDeviceIdInput = ""
                    },
                    variant = KButtonVariant.Primary,
                    size = KButtonSize.Md,
                    loading = isBusy,
                    enabled = !isBusy && !effectiveRekeyRequired && trimmedAddId.isNotEmpty() && !addInputInvalid,
                    fullWidth = true,
                    modifier = Modifier.testTag("confidential-add-device-submit"),
                )
            }
        }

        // Device list
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.confidential_devices_list_heading),
                style = NativeTypography.mobile.headline,
                color = palette.ink,
            )
            KButton(
                label = stringResource(R.string.confidential_devices_refresh_action),
                onClick = onRefresh,
                variant = KButtonVariant.Tertiary,
                size = KButtonSize.Sm,
                enabled = !isBusy,
                modifier = Modifier.testTag("confidential-devices-refresh"),
            )
        }

        val devices = state?.devices.orEmpty()
        if (devices.isEmpty()) {
            Text(
                text = stringResource(R.string.confidential_devices_empty),
                style = NativeTypography.mobile.bodyCompact,
                color = palette.ink2,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                devices.forEach { device ->
                    ConfidentialDeviceRowCard(
                        device = device,
                        canManageDevices = canManageDevices,
                        isBusy = isBusy,
                        onInspectCode = { onInspectSecurityCode(device) },
                        onRequestRemove = { pendingDestructive = PendingDestructiveDeviceAction.RemovePeer(device.deviceId) },
                        onRequestRetirePeer = { pendingDestructive = PendingDestructiveDeviceAction.RetirePeer(device.deviceId) },
                        onRequestSelfRetire = { pendingDestructive = PendingDestructiveDeviceAction.SelfRetire(device.deviceId) },
                        onRequestSelfRevoke = { pendingDestructive = PendingDestructiveDeviceAction.SelfRevoke(device.deviceId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ConfidentialDeviceRowCard(
    device: ConfidentialRoomDeviceInfo,
    canManageDevices: Boolean,
    isBusy: Boolean,
    onInspectCode: () -> Unit,
    onRequestRemove: () -> Unit,
    onRequestRetirePeer: () -> Unit,
    onRequestSelfRetire: () -> Unit,
    onRequestSelfRevoke: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    KCard(modifier = Modifier.fillMaxWidth().testTag("confidential-device-row-${device.deviceId}")) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (device.isOwn) {
                    stringResource(R.string.confidential_this_device_label)
                } else {
                    stringResource(R.string.confidential_sender_device, device.deviceId.take(8))
                },
                style = NativeTypography.mobile.author,
                color = palette.ink,
            )
            DeviceTrustBadge(
                trustState = device.trustState,
                modifier = Modifier.testTag("confidential-device-badge-${device.deviceId}"),
            )
        }
        Text(
            text = device.deviceId,
            style = NativeTypography.mobile.mono,
            color = palette.ink3,
        )
        HorizontalDivider(thickness = KoderaTokens.Mobile.Border.hairline, color = palette.borderSoft)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KButton(
                label = stringResource(
                    if (device.isOwn) R.string.confidential_view_security_code_action
                    else R.string.confidential_verify_security_code_action
                ),
                onClick = onInspectCode,
                variant = KButtonVariant.Secondary,
                size = KButtonSize.Sm,
                enabled = !isBusy,
                modifier = Modifier.testTag("confidential-inspect-code-${device.deviceId}"),
            )
            if (device.isOwn) {
                KButton(
                    label = stringResource(R.string.confidential_self_retire_action),
                    onClick = onRequestSelfRetire,
                    variant = KButtonVariant.Tertiary,
                    size = KButtonSize.Sm,
                    enabled = !isBusy,
                    modifier = Modifier.testTag("confidential-self-retire-button"),
                )
                KButton(
                    label = stringResource(R.string.confidential_self_revoke_action),
                    onClick = onRequestSelfRevoke,
                    variant = KButtonVariant.Destructive,
                    size = KButtonSize.Sm,
                    enabled = !isBusy,
                    modifier = Modifier.testTag("confidential-self-revoke-button"),
                )
            } else if (canManageDevices) {
                KButton(
                    label = stringResource(R.string.confidential_retire_device_action),
                    onClick = onRequestRetirePeer,
                    variant = KButtonVariant.Tertiary,
                    size = KButtonSize.Sm,
                    enabled = !isBusy,
                    modifier = Modifier.testTag("confidential-retire-device-${device.deviceId}"),
                )
                KButton(
                    label = stringResource(R.string.confidential_remove_device_action),
                    onClick = onRequestRemove,
                    variant = KButtonVariant.Destructive,
                    size = KButtonSize.Sm,
                    enabled = !isBusy,
                    modifier = Modifier.testTag("confidential-remove-device-${device.deviceId}"),
                )
            }
        }
    }
}

@Composable
private fun DestructiveConfirmationCard(
    action: PendingDestructiveDeviceAction,
    isBusy: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val (titleRes, bodyRes, confirmRes) = when (action) {
        is PendingDestructiveDeviceAction.RemovePeer -> Triple(
            R.string.confidential_confirm_remove_title,
            R.string.confidential_confirm_remove_body,
            R.string.confidential_remove_device_action,
        )
        is PendingDestructiveDeviceAction.RetirePeer -> Triple(
            R.string.confidential_confirm_retire_peer_title,
            R.string.confidential_confirm_retire_peer_body,
            R.string.confidential_retire_device_action,
        )
        is PendingDestructiveDeviceAction.SelfRetire -> Triple(
            R.string.confidential_confirm_self_retire_title,
            R.string.confidential_confirm_self_retire_body,
            R.string.confidential_self_retire_action,
        )
        is PendingDestructiveDeviceAction.SelfRevoke -> Triple(
            R.string.confidential_confirm_self_revoke_title,
            R.string.confidential_confirm_self_revoke_body,
            R.string.confidential_self_revoke_action,
        )
    }
    KCard(modifier = Modifier.fillMaxWidth().testTag("confidential-destructive-confirm")) {
        Text(
            text = stringResource(titleRes),
            style = NativeTypography.mobile.headline,
            color = palette.badInk,
        )
        Text(
            text = stringResource(bodyRes),
            style = NativeTypography.mobile.bodyCompact,
            color = palette.ink2,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
        ) {
            KButton(
                label = stringResource(R.string.confidential_cancel_action),
                onClick = onCancel,
                variant = KButtonVariant.Secondary,
                size = KButtonSize.Sm,
                enabled = !isBusy,
                modifier = Modifier.testTag("confidential-destructive-cancel"),
            )
            KButton(
                label = stringResource(confirmRes),
                onClick = onConfirm,
                variant = KButtonVariant.Destructive,
                size = KButtonSize.Sm,
                loading = isBusy,
                enabled = !isBusy,
                modifier = Modifier.testTag("confidential-destructive-proceed"),
            )
        }
    }
}

private fun deviceFailureMessageRes(failure: ConfidentialRoomFailure): Int = when (failure) {
    ConfidentialRoomFailure.PROTOCOL_VIOLATION -> R.string.confidential_invalid_device_id
    ConfidentialRoomFailure.FORBIDDEN, ConfidentialRoomFailure.UNAUTHORISED -> R.string.confidential_failure_forbidden
    ConfidentialRoomFailure.REKEY_REQUIRED -> R.string.confidential_rekey_banner
    ConfidentialRoomFailure.CONFLICT, ConfidentialRoomFailure.DEVICE_UNAVAILABLE -> R.string.confidential_failure_conflict
    ConfidentialRoomFailure.NETWORK -> R.string.confidential_failure_network
    ConfidentialRoomFailure.STORAGE -> R.string.confidential_failure_storage
    else -> R.string.confidential_failure_generic
}
