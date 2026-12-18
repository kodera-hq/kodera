package io.kodera.android.confidential

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import io.kodera.android.BuildConfig
import io.kodera.android.R
import io.kodera.android.client.confidential.ConfidentialBoundaryState
import io.kodera.android.client.confidential.ConfidentialComposerValidationError
import io.kodera.android.client.confidential.ConfidentialDeviceTrustState
import io.kodera.android.client.confidential.ConfidentialMessageDeliveryState
import io.kodera.android.client.confidential.ConfidentialProtocolConstants
import io.kodera.android.client.confidential.ConfidentialQuarantineReason
import io.kodera.android.client.confidential.ConfidentialRoomFailure
import io.kodera.android.client.confidential.ConfidentialRoomStop
import io.kodera.android.client.confidential.ConfidentialStagedAttachment
import io.kodera.android.client.confidential.ConfidentialSurfaceState
import io.kodera.android.client.confidential.ConfidentialTimelineItem
import io.kodera.android.client.confidential.ConfidentialUnsupportedReason
import io.kodera.android.client.confidential.ConfidentialVerificationLevel
import io.kodera.android.client.confidential.ConfidentialVisibleAttachment
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonSize
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KEmptyState
import io.kodera.android.ui.kit.KIcon
import io.kodera.android.ui.kit.KIconButton
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KIconSize
import io.kodera.android.ui.kit.KSkeleton
import io.kodera.android.ui.kit.KToast
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Dedicated confidential conversation surface replacing the ordinary plaintext timeline & composer
 * whenever a channel is confidential or quarantined.
 *
 * Defense-in-depth: in Release builds (`!BuildConfig.DEBUG`), unconditionally renders the
 * fail-closed non-plaintext notice with zero plaintext timeline and zero composer.
 */
@Composable
fun ConfidentialConversationScreen(
    controller: ConfidentialConversationController,
    onBack: () -> Unit,
    accessEnded: Boolean = false,
) {
    val palette = LocalKoderaPalette.current
    val context = LocalContext.current
    val effectiveAccessEnded = accessEnded || controller.accessEnded
    val effectiveState: ConfidentialSurfaceState = if (!BuildConfig.DEBUG) {
        ConfidentialSurfaceState.ReleaseDisabled
    } else {
        controller.surfaceState
    }

    var showDeviceIdCopied by remember(controller) { mutableStateOf(false) }
    var showDevicesSheet by remember(controller) { mutableStateOf(false) }
    var inspectedDeviceId by remember(controller) { mutableStateOf<String?>(null) }
    LaunchedEffect(showDeviceIdCopied) {
        if (showDeviceIdCopied) {
            delay(2_500L)
            showDeviceIdCopied = false
        }
    }
    val openDevicesSheet = {
        if (BuildConfig.DEBUG && controller.canInspectDevices) {
            controller.clearDeviceActionFeedback()
            controller.refreshDevices()
            showDevicesSheet = true
        }
    }

    val documentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null && BuildConfig.DEBUG && effectiveState.canSendMessages) {
            readPickedConfidentialFile(context, uri)?.let { (name, mime, bytes) ->
                try {
                    controller.stageAttachment(name, mime, bytes)
                } finally {
                    bytes.fill(0)
                }
            }
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .testTag("confidential-screen"),
        color = palette.page,
        contentColor = palette.ink,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            ConfidentialTopBar(
                channelName = controller.scope.channelName,
                boundaryState = effectiveState.boundaryState,
                showRefresh = BuildConfig.DEBUG && !effectiveAccessEnded &&
                    (effectiveState.showsRetryAction || effectiveState is ConfidentialSurfaceState.Ready),
                refreshEnabled = !controller.isBusy,
                showDevices = BuildConfig.DEBUG && !effectiveAccessEnded && controller.canInspectDevices,
                onBack = onBack,
                onRefresh = controller::retry,
                onOpenDevices = openDevicesSheet,
            )
            HorizontalDivider(thickness = KoderaTokens.Mobile.Border.hairline, color = palette.borderSoft)

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (effectiveAccessEnded) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(KoderaTokens.Space.s4),
                        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
                    ) {
                        KBanner(
                            message = stringResource(R.string.messages_access_ended),
                            tone = KBannerTone.Error,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
                    ConfidentialSurfaceBody(
                        controller = controller,
                        state = effectiveState,
                        onCopyDeviceId = { deviceId ->
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            clipboard?.setPrimaryClip(ClipData.newPlainText(deviceId, deviceId))
                            showDeviceIdCopied = true
                        },
                    )
                }

                if (showDeviceIdCopied) {
                    KToast(
                        message = stringResource(R.string.confidential_device_id_copied),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(KoderaTokens.Space.s4),
                    )
                }
            }

            if (BuildConfig.DEBUG && !effectiveAccessEnded && effectiveState.showsComposer) {
                ConfidentialComposerBar(
                    controller = controller,
                    composerEnabled = effectiveState.canSendMessages,
                    onPickAttachment = {
                        documentLauncher.launch(arrayOf("*/*"))
                    },
                )
            }
        }
    }

    if (BuildConfig.DEBUG && !effectiveAccessEnded && controller.effectiveFeatureGate.isEnabled) {
        if (showDevicesSheet) {
            ConfidentialDevicesSheet(
                state = controller.roomDevices,
                rekeyRequired = (effectiveState as? ConfidentialSurfaceState.Ready)?.rekeyRequired == true,
                canManageDevices = controller.canManageDevices,
                isBusy = controller.isDeviceActionBusy,
                actionNotice = controller.deviceActionNotice,
                actionError = controller.deviceActionError,
                isFeatureEnabled = controller.effectiveFeatureGate.isEnabled,
                onRefresh = controller::refreshDevices,
                onAddDevice = controller::addDevice,
                onRemoveDevice = controller::removeDevice,
                onRetireDevice = controller::retireParticipant,
                onRevokeDevice = controller::revokeDevice,
                onRekeyRoom = { controller.rekeyRoom() },
                onInspectSecurityCode = { device ->
                    inspectedDeviceId = device.deviceId
                },
                onDismissRequest = {
                    showDevicesSheet = false
                    if (controller.surfaceState !is ConfidentialSurfaceState.DeviceSetupRequired) {
                        controller.clearDeviceActionFeedback()
                    }
                },
            )
        }

        val targetInspectId = inspectedDeviceId
        val devicesSnapshot = controller.roomDevices
        if (targetInspectId != null && devicesSnapshot != null) {
            val selectedDevice = devicesSnapshot.devices.firstOrNull { it.deviceId == targetInspectId }
            SecurityCodeVerificationSheet(
                ownDeviceId = devicesSnapshot.ownDeviceId,
                ownSecurityCode = devicesSnapshot.ownSecurityCode,
                peerDevice = selectedDevice?.takeUnless { it.isOwn },
                isBusy = controller.isDeviceActionBusy,
                isFeatureEnabled = controller.effectiveFeatureGate.isEnabled,
                onPublishOwnBundle = controller::publishOwnVerificationBundle,
                onMarkVerified = controller::trustDevice,
                onRemoveVerification = controller::untrustDevice,
                onDismissRequest = { inspectedDeviceId = null },
            )
        }
    }
}

@Composable
private fun ConfidentialTopBar(
    channelName: String,
    boundaryState: ConfidentialBoundaryState,
    showRefresh: Boolean,
    refreshEnabled: Boolean,
    showDevices: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpenDevices: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.surface)
            .padding(horizontal = KoderaTokens.Space.s4, vertical = KoderaTokens.Space.s2),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
        ) {
            KIconButton(KIconName.Back, stringResource(R.string.conversation_back), onBack)
            KIcon(
                icon = KIconName.Lock,
                contentDescription = null,
                size = KIconSize.Sm,
                tint = palette.accentInk,
            )
            Text(
                text = channelName,
                style = NativeTypography.mobile.headline,
                color = palette.ink,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (showDevices) {
                KIconButton(
                    icon = KIconName.Person,
                    contentDescription = stringResource(R.string.confidential_devices_open_action),
                    onClick = onOpenDevices,
                    modifier = Modifier.testTag("confidential-devices-button"),
                )
            }
            if (showRefresh) {
                KIconButton(
                    icon = KIconName.Refresh,
                    contentDescription = stringResource(R.string.conversation_sync_refresh),
                    onClick = onRefresh,
                    enabled = refreshEnabled,
                )
            }
        }
        ConfidentialBoundaryPill(
            boundaryState = boundaryState,
            onClick = if (showDevices) onOpenDevices else null,
        )
    }
}

@Composable
private fun ConfidentialBoundaryPill(
    boundaryState: ConfidentialBoundaryState,
    onClick: (() -> Unit)? = null,
) {
    val palette = LocalKoderaPalette.current
    val (labelRes, container, content) = when (boundaryState) {
        ConfidentialBoundaryState.ConfidentialVerified ->
            Triple(R.string.confidential_boundary_verified, palette.okSoft, palette.okInk)
        ConfidentialBoundaryState.ConfidentialUnverified ->
            Triple(R.string.confidential_boundary_unverified, palette.warnSoft, palette.warnInk)
        is ConfidentialBoundaryState.Quarantined ->
            Triple(R.string.confidential_boundary_quarantined, palette.badSoft, palette.badInk)
        else ->
            Triple(R.string.confidential_boundary_unavailable, palette.muted, palette.ink2)
    }
    Row(
        modifier = Modifier
            .testTag("confidential-boundary-pill")
            .clip(CircleShape)
            .background(container, CircleShape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s1),
        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KIcon(
            icon = if (boundaryState == ConfidentialBoundaryState.ConfidentialVerified) KIconName.Check else KIconName.Lock,
            contentDescription = null,
            size = KIconSize.Sm,
            tint = content,
        )
        Text(
            text = stringResource(labelRes),
            style = NativeTypography.mobile.caption,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ConfidentialSurfaceBody(
    controller: ConfidentialConversationController,
    state: ConfidentialSurfaceState,
    onCopyDeviceId: (String) -> Unit,
) {
    val palette = LocalKoderaPalette.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = KoderaTokens.Space.s4, vertical = KoderaTokens.Space.s3),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
    ) {
        controller.unsupportedNotice?.let { reason ->
            KBanner(
                message = stringResource(unsupportedMessageRes(reason)),
                tone = KBannerTone.Warn,
                actionLabel = stringResource(R.string.kit_toast_dismiss),
                onAction = controller::dismissUnsupportedNotice,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("confidential-unsupported-notice"),
            )
        }

        when (state) {
            ConfidentialSurfaceState.ReleaseDisabled -> {
                ConfidentialNoticeCard(
                    icon = KIconName.Lock,
                    title = stringResource(R.string.confidential_release_disabled_title),
                    body = stringResource(R.string.confidential_release_disabled_body),
                    tag = "confidential-release-disabled",
                )
            }

            ConfidentialSurfaceState.FeatureDisabled -> {
                ConfidentialNoticeCard(
                    icon = KIconName.Lock,
                    title = stringResource(R.string.confidential_release_disabled_title),
                    body = stringResource(R.string.confidential_feature_disabled_body),
                    tag = "confidential-feature-disabled",
                )
            }

            ConfidentialSurfaceState.DeviceLocked -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
                ) {
                    ConfidentialNoticeCard(
                        icon = KIconName.Lock,
                        title = stringResource(R.string.confidential_device_locked_title),
                        body = stringResource(R.string.confidential_device_locked_body),
                        tag = "confidential-device-locked",
                    )
                    if (controller.canUnlockDevice) {
                        KButton(
                            label = stringResource(R.string.confidential_device_unlock_action),
                            onClick = controller::unlockDevice,
                            variant = KButtonVariant.Primary,
                            loading = controller.isBusy,
                            modifier = Modifier.testTag("confidential-unlock-button"),
                        )
                    }
                }
            }

            ConfidentialSurfaceState.DeviceSetupRequired -> {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
                ) {
                    controller.deviceActionError?.let { actionError ->
                        KBanner(
                            message = stringResource(transientFailureMessageRes(actionError)),
                            tone = KBannerTone.Error,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("confidential-device-setup-error"),
                        )
                    }
                    ConfidentialNoticeCard(
                        icon = KIconName.Settings,
                        title = stringResource(R.string.confidential_device_setup_title),
                        body = stringResource(R.string.confidential_device_setup_body),
                        tag = "confidential-device-setup",
                    )
                }
            }

            ConfidentialSurfaceState.Resolving -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("confidential-resolving"),
                    verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
                ) {
                    repeat(3) { index ->
                        KSkeleton(
                            modifier = Modifier.fillMaxWidth(0.85f - index * 0.15f),
                            height = KoderaTokens.Space.s4,
                        )
                    }
                    Text(
                        text = stringResource(R.string.confidential_resolving),
                        style = NativeTypography.mobile.footnote,
                        color = palette.ink2,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }

            is ConfidentialSurfaceState.RelayUnavailable -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("confidential-relay-unavailable"),
                    verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
                ) {
                    KBanner(
                        message = stringResource(R.string.confidential_service_unavailable),
                        tone = KBannerTone.Warn,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    state.retryAfterSeconds?.takeIf { it > 0 }?.let { seconds ->
                        Text(
                            text = stringResource(R.string.confidential_retry_after_hint, seconds),
                            style = NativeTypography.mobile.footnote,
                            color = palette.ink2,
                        )
                    }
                    KButton(
                        label = stringResource(R.string.confidential_retry_action),
                        onClick = controller::retry,
                        variant = KButtonVariant.Secondary,
                        size = KButtonSize.Md,
                        loading = controller.isBusy,
                        modifier = Modifier.testTag("confidential-retry-button"),
                    )
                }
            }

            is ConfidentialSurfaceState.AwaitingKeys -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .testTag("confidential-awaiting-keys"),
                    verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
                ) {
                    KBanner(
                        message = stringResource(
                            if (state.roomExists) {
                                R.string.confidential_awaiting_keys_exists
                            } else {
                                R.string.confidential_awaiting_keys_no_group
                            }
                        ),
                        tone = KBannerTone.Info,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    DeviceIdentifierCard(
                        ownDeviceId = state.ownDeviceId,
                        onCopy = { onCopyDeviceId(state.ownDeviceId) },
                    )
                    if (!state.roomExists && controller.canCreateRoom) {
                        KButton(
                            label = stringResource(R.string.confidential_create_action),
                            onClick = controller::createRoom,
                            variant = KButtonVariant.Primary,
                            size = KButtonSize.Md,
                            loading = controller.isBusy,
                            modifier = Modifier.testTag("confidential-create-button"),
                        )
                    }
                }
            }

            is ConfidentialSurfaceState.Quarantined -> {
                KBanner(
                    message = stringResource(quarantineMessageRes(state.reason)),
                    tone = KBannerTone.Error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("confidential-quarantined"),
                )
            }

            is ConfidentialSurfaceState.UnsupportedFeature -> {
                KBanner(
                    message = stringResource(unsupportedMessageRes(state.reason)),
                    tone = KBannerTone.Warn,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("confidential-unsupported"),
                )
            }

            is ConfidentialSurfaceState.TerminalStop -> {
                // Terminal stop: NO Retry button, composer hidden, read-only history preserved.
                KBanner(
                    message = stringResource(terminalStopMessageRes(state.stop)),
                    tone = KBannerTone.Error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("confidential-terminal-stop"),
                )
                ConfidentialTimelineList(
                    items = controller.timelineItems,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }

            is ConfidentialSurfaceState.TransientFailure -> {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                ) {
                    KBanner(
                        message = stringResource(transientFailureMessageRes(state.failure)),
                        tone = KBannerTone.Error,
                        actionLabel = stringResource(R.string.confidential_retry_action),
                        onAction = controller::retry,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("confidential-transient-failure"),
                    )
                }
                ConfidentialTimelineList(
                    items = controller.timelineItems,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }

            is ConfidentialSurfaceState.Ready -> {
                if (state.rekeyRequired) {
                    KBanner(
                        message = stringResource(R.string.confidential_rekey_banner),
                        tone = KBannerTone.Warn,
                        actionLabel = if (controller.canManageDevices) {
                            stringResource(R.string.confidential_rekey_action)
                        } else {
                            null
                        },
                        onAction = if (controller.canManageDevices && !controller.isDeviceActionBusy) {
                            { controller.rekeyRoom() }
                        } else {
                            null
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("confidential-rekey-banner"),
                    )
                }
                when (controller.peerVerificationAlert) {
                    ConfidentialDeviceTrustState.INVALID -> {
                        KBanner(
                            message = stringResource(R.string.confidential_trust_invalid_warning),
                            tone = KBannerTone.Error,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("confidential-peer-verification-alert"),
                        )
                    }
                    ConfidentialDeviceTrustState.KEY_CHANGED -> {
                        KBanner(
                            message = stringResource(R.string.confidential_trust_key_changed_warning),
                            tone = KBannerTone.Warn,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("confidential-peer-verification-alert"),
                        )
                    }
                    else -> {
                        if (!state.rekeyRequired && state.verification == ConfidentialVerificationLevel.UNVERIFIED) {
                            KBanner(
                                message = stringResource(R.string.confidential_unverified_banner),
                                tone = KBannerTone.Warn,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("confidential-unverified-banner"),
                            )
                        }
                    }
                }
                ConfidentialTimelineList(
                    items = controller.timelineItems,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun ConfidentialNoticeCard(
    icon: KIconName,
    title: String,
    body: String,
    tag: String,
) {
    val palette = LocalKoderaPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag)
            .clip(RoundedCornerShape(KoderaTokens.Radius.lg))
            .background(palette.surface)
            .border(BorderStroke(KoderaTokens.Mobile.Border.hairline, palette.borderSoft), RoundedCornerShape(KoderaTokens.Radius.lg))
            .padding(KoderaTokens.Space.s4),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KIcon(icon = icon, contentDescription = null, size = KIconSize.Md, tint = palette.accentInk)
            Text(text = title, style = NativeTypography.mobile.headline, color = palette.ink)
        }
        Text(
            text = body,
            style = NativeTypography.mobile.bodyCompact,
            color = palette.ink2,
        )
    }
}

@Composable
private fun DeviceIdentifierCard(
    ownDeviceId: String,
    onCopy: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(KoderaTokens.Radius.md))
            .background(palette.surface)
            .border(BorderStroke(KoderaTokens.Mobile.Border.hairline, palette.borderSoft), RoundedCornerShape(KoderaTokens.Radius.md))
            .padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s2),
        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
        ) {
            Text(
                text = stringResource(R.string.confidential_device_id_label),
                style = NativeTypography.mobile.caption,
                color = palette.ink3,
            )
            Text(
                text = ownDeviceId,
                style = NativeTypography.mobile.mono,
                color = palette.ink,
                modifier = Modifier.testTag("confidential-own-device"),
            )
        }
        KIconButton(
            icon = KIconName.Copy,
            contentDescription = stringResource(R.string.confidential_copy_device_id),
            onClick = onCopy,
            modifier = Modifier.testTag("confidential-copy-device-button"),
        )
    }
}

@Composable
private fun ConfidentialTimelineList(
    items: List<ConfidentialTimelineItem>,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            KEmptyState(
                icon = KIconName.Lock,
                title = stringResource(R.string.confidential_empty_timeline),
            )
        }
        return
    }
    LazyColumn(
        modifier = modifier.testTag("confidential-timeline"),
        contentPadding = PaddingValues(vertical = KoderaTokens.Space.s2),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        items(items, key = { it.key }) { item ->
            ConfidentialMessageRow(item = item)
        }
    }
}

@Composable
private fun ConfidentialMessageRow(item: ConfidentialTimelineItem) {
    val palette = LocalKoderaPalette.current
    val senderLabel = if (item.isOwn) {
        stringResource(R.string.confidential_sender_you)
    } else {
        stringResource(R.string.confidential_sender_device, item.senderDeviceId.take(8))
    }
    val deliveryLabelRes = if (item.isOwn) {
        when (item.deliveryState) {
            ConfidentialMessageDeliveryState.SENDING -> R.string.confidential_delivery_sending
            ConfidentialMessageDeliveryState.DELIVERED -> R.string.confidential_delivery_delivered
            ConfidentialMessageDeliveryState.UNSAVED -> R.string.confidential_delivery_unsaved
            ConfidentialMessageDeliveryState.FAILED -> R.string.confidential_delivery_failed
            ConfidentialMessageDeliveryState.UNDECRYPTABLE -> null
        }
    } else {
        null
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(KoderaTokens.Radius.md))
            .background(palette.surface)
            .padding(KoderaTokens.Space.s3),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = senderLabel,
                style = NativeTypography.mobile.author,
                color = palette.ink,
            )
            if (deliveryLabelRes != null) {
                Text(
                    text = stringResource(deliveryLabelRes),
                    style = NativeTypography.mobile.caption,
                    color = if (item.deliveryState == ConfidentialMessageDeliveryState.FAILED) palette.badInk else palette.ink3,
                )
            }
        }
        val itemText = item.text
        if (item.deliveryState == ConfidentialMessageDeliveryState.UNDECRYPTABLE || itemText == null) {
            Text(
                text = stringResource(R.string.confidential_undecryptable),
                style = NativeTypography.mobile.bodyCompact.copy(fontStyle = FontStyle.Italic),
                color = palette.ink3,
            )
        } else {
            if (itemText.isNotEmpty()) {
                Text(
                    text = itemText,
                    style = NativeTypography.mobile.body,
                    color = palette.ink,
                )
            }
            for (attachment in item.attachments) {
                ConfidentialReceivedAttachmentRow(attachment = attachment)
            }
        }
    }
}

@Composable
private fun ConfidentialReceivedAttachmentRow(attachment: ConfidentialVisibleAttachment) {
    val palette = LocalKoderaPalette.current
    val sizeText = formatConfidentialFileSize(attachment.sizeBytes)
    Text(
        text = stringResource(R.string.confidential_attachment_protected, attachment.name, sizeText),
        style = NativeTypography.mobile.caption,
        color = palette.ink3,
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.muted, RoundedCornerShape(KoderaTokens.Radius.sm))
            .padding(horizontal = KoderaTokens.Space.s2, vertical = KoderaTokens.Space.s1),
    )
}

@Composable
private fun ConfidentialComposerBar(
    controller: ConfidentialConversationController,
    composerEnabled: Boolean,
    onPickAttachment: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("confidential-composer")
            .background(palette.surface)
            .padding(horizontal = KoderaTokens.Space.s4, vertical = KoderaTokens.Space.s2),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        HorizontalDivider(thickness = KoderaTokens.Mobile.Border.hairline, color = palette.borderSoft)

        val validationRes = controller.composerValidationError?.let(::validationErrorRes)
            ?: if (controller.attachmentUploadUnavailable) R.string.confidential_validation_attachment_unavailable else null
        if (validationRes != null) {
            Text(
                text = stringResource(validationRes),
                style = NativeTypography.mobile.caption,
                color = palette.badInk,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        if (controller.stagedAttachments.isNotEmpty()) {
            StagedAttachmentsRow(
                attachments = controller.stagedAttachments,
                onRemove = controller::removeStagedAttachment,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KIconButton(
                icon = KIconName.Add,
                contentDescription = stringResource(R.string.confidential_attach_action),
                onClick = onPickAttachment,
                enabled = composerEnabled && controller.canStageAttachment,
                modifier = Modifier.testTag("confidential-attach-button"),
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = KoderaTokens.Mobile.HitTarget.minimum)
                    .clip(RoundedCornerShape(KoderaTokens.Radius.md))
                    .background(if (composerEnabled) palette.muted else palette.disabled)
                    .padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s2),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (controller.composerText.isEmpty()) {
                    Text(
                        text = stringResource(R.string.confidential_composer_placeholder),
                        style = NativeTypography.mobile.body,
                        color = palette.ink3,
                    )
                }
                BasicTextField(
                    value = controller.composerText,
                    onValueChange = controller::updateComposerText,
                    enabled = composerEnabled,
                    textStyle = NativeTypography.mobile.body.copy(color = palette.ink),
                    cursorBrush = SolidColor(palette.accentInk),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("confidential-composer-input"),
                )
            }
            KButton(
                label = stringResource(R.string.confidential_send_action),
                onClick = { controller.sendMessage() },
                variant = KButtonVariant.Primary,
                size = KButtonSize.Sm,
                enabled = composerEnabled && controller.canSend,
                modifier = Modifier.testTag("confidential-send-button"),
            )
        }
    }
}

@Composable
private fun StagedAttachmentsRow(
    attachments: List<ConfidentialStagedAttachment>,
    onRemove: (Int) -> Unit,
) {
    val palette = LocalKoderaPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1)) {
        attachments.forEachIndexed { index, attachment ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(KoderaTokens.Radius.sm))
                    .background(palette.muted)
                    .padding(horizontal = KoderaTokens.Space.s2, vertical = KoderaTokens.Space.s1),
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${attachment.fileName} (${formatConfidentialFileSize(attachment.sizeBytes)})",
                    style = NativeTypography.mobile.caption,
                    color = palette.ink2,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                KIconButton(
                    icon = KIconName.Close,
                    contentDescription = stringResource(R.string.conversation_remove_attachment),
                    onClick = { onRemove(index) },
                )
            }
        }
    }
}

@StringRes
private fun quarantineMessageRes(reason: ConfidentialQuarantineReason): Int = when (reason) {
    ConfidentialQuarantineReason.MARKER_REMOVED -> R.string.confidential_quarantined_marker_removed
    ConfidentialQuarantineReason.INVALID_BOUNDARY -> R.string.confidential_quarantined_invalid
    ConfidentialQuarantineReason.CHANNEL_MISMATCH -> R.string.confidential_quarantined_mismatch
}

@StringRes
private fun terminalStopMessageRes(stop: ConfidentialRoomStop): Int = when (stop) {
    ConfidentialRoomStop.RE_ADMISSION_REQUIRED -> R.string.confidential_terminal_readmission
    ConfidentialRoomStop.CATCH_UP_REQUIRED -> R.string.confidential_terminal_catchup
}

@StringRes
private fun unsupportedMessageRes(reason: ConfidentialUnsupportedReason): Int = when (reason) {
    ConfidentialUnsupportedReason.LEGACY_ENCRYPTION -> R.string.confidential_unsupported_legacy
    ConfidentialUnsupportedReason.CONFIDENTIAL_CALLS -> R.string.confidential_unsupported_calls
    ConfidentialUnsupportedReason.CONFIDENTIAL_PAGES -> R.string.confidential_unsupported_pages
}

@StringRes
private fun transientFailureMessageRes(failure: ConfidentialRoomFailure): Int = when (failure) {
    ConfidentialRoomFailure.NETWORK -> R.string.confidential_failure_network
    ConfidentialRoomFailure.CONFLICT -> R.string.confidential_failure_conflict
    ConfidentialRoomFailure.FORBIDDEN, ConfidentialRoomFailure.UNAUTHORISED -> R.string.confidential_failure_forbidden
    ConfidentialRoomFailure.STORAGE -> R.string.confidential_failure_storage
    else -> R.string.confidential_failure_generic
}

@StringRes
private fun validationErrorRes(error: ConfidentialComposerValidationError): Int = when (error) {
    ConfidentialComposerValidationError.TEXT_TOO_LONG_UTF16,
    ConfidentialComposerValidationError.TEXT_TOO_LONG_UTF8 -> R.string.confidential_validation_text_too_long
    ConfidentialComposerValidationError.LONE_SURROGATE,
    ConfidentialComposerValidationError.EMPTY_MESSAGE,
    ConfidentialComposerValidationError.INVALID_ATTACHMENT_METADATA,
    ConfidentialComposerValidationError.ATTACHMENT_EMPTY -> R.string.confidential_validation_invalid_text
    ConfidentialComposerValidationError.TOO_MANY_ATTACHMENTS -> R.string.confidential_validation_too_many_attachments
    ConfidentialComposerValidationError.ATTACHMENT_TOO_LARGE -> R.string.confidential_validation_attachment_too_large
}

internal fun formatConfidentialFileSize(sizeBytes: Long): String {
    if (sizeBytes < 1_000L) return "${sizeBytes.coerceAtLeast(0L)} B"
    val kb = sizeBytes / 1_000.0
    if (kb < 1_000.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = sizeBytes / 1_000_000.0
    return String.format(Locale.US, "%.1f MB", mb)
}

private fun readPickedConfidentialFile(context: Context, uri: Uri): Triple<String, String, ByteArray>? {
    val resolver = context.contentResolver
    var fileName = "file"
    var reportedSize = -1L
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                fileName = cursor.getString(nameIdx) ?: "file"
            }
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                reportedSize = cursor.getLong(sizeIdx)
            }
        }
    }
    if (reportedSize > ConfidentialProtocolConstants.MAX_ATTACHMENT_PLAINTEXT_BYTES) {
        return null
    }
    val mime = resolver.getType(uri) ?: ConfidentialProtocolConstants.SEALED_ATTACHMENT_STORAGE_MIME
    val stream = resolver.openInputStream(uri) ?: return null
    return stream.use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16_384)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > ConfidentialProtocolConstants.MAX_ATTACHMENT_PLAINTEXT_BYTES) {
                return@use null
            }
            out.write(buffer, 0, read)
        }
        val bytes = out.toByteArray()
        if (bytes.isEmpty()) null else Triple(fileName, mime, bytes)
    }
}
