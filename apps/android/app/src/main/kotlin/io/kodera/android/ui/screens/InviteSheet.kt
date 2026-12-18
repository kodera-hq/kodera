package io.kodera.android.ui.screens

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import io.kodera.android.R
import io.kodera.android.app.DeepLinkTarget
import io.kodera.android.session.IncomingInvitePreviewState
import io.kodera.android.session.ProductionInviteController
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonSize
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KCard
import io.kodera.android.ui.kit.KSectionHeader
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.kit.KTextField
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

/**
 * Production Invitations sheet (`B14`):
 * Gated strictly on server-computed `workspace.canInvite` or `channel.canInvite`.
 * Creates, copies, shares, and revokes server-issued workspace/channel invite links
 * (never client-constructing any origin) plus optional organisation email invitations for admins.
 */
@Composable
internal fun InviteSheet(
    organisationId: String,
    channelId: String?,
    channelName: String?,
    canInvite: Boolean,
    canManageWorkspace: Boolean,
    controller: ProductionInviteController,
    onDismiss: () -> Unit,
    onCopyText: ((String) -> Unit)? = null,
) {
    if (!canInvite) return
    val palette = LocalKoderaPalette.current
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]?.language ?: "en"
    var copiedNoticeRes by rememberSaveable { mutableStateOf<Int?>(null) }
    var emailInput by rememberSaveable { mutableStateOf("") }

    val shareTitle = stringResource(R.string.prod_invite_share_link)
    val shareLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { }

    val copySink: (String) -> Unit = onCopyText ?: { text ->
        val clip = ClipData.newPlainText(shareTitle, text).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
    }

    LaunchedEffect(organisationId, canManageWorkspace) {
        controller.resetNotices()
        controller.loadInviteLinks(organisationId)
        if (canManageWorkspace) {
            controller.loadOrgInvitations(organisationId)
        }
    }

    val sheetTitle = if (channelName != null) {
        stringResource(R.string.prod_invite_channel_title, channelName)
    } else {
        stringResource(R.string.prod_invite_sheet_title)
    }

    KSheet(
        onDismissRequest = onDismiss,
        title = sheetTitle,
        skipPartiallyExpanded = true,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
        ) {
            controller.errorRes?.let { err ->
                KBanner(
                    message = stringResource(err),
                    tone = KBannerTone.Warn,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            copiedNoticeRes?.let { noticeRes ->
                KBanner(
                    message = stringResource(noticeRes),
                    tone = KBannerTone.Info,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            controller.statusNoticeRes?.let { notice ->
                KBanner(
                    message = stringResource(notice),
                    tone = KBannerTone.Info,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            KButton(
                label = stringResource(R.string.prod_invite_create_link),
                onClick = {
                    copiedNoticeRes = null
                    controller.createInviteLink(organisationId = organisationId, channelId = channelId)
                },
                enabled = !controller.isBusy,
                fullWidth = true,
            )

            controller.latestCreatedLink?.let { created ->
                val serverShareUrl = created.resolvedShareUrl
                KCard(modifier = Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                        if (serverShareUrl != null) {
                            Text(
                                text = serverShareUrl,
                                style = NativeTypography.monoCaption,
                                color = palette.ink,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                                KButton(
                                    label = stringResource(R.string.prod_invite_copy_link),
                                    onClick = {
                                        copySink(serverShareUrl)
                                        copiedNoticeRes = R.string.prod_invite_copied
                                    },
                                    size = KButtonSize.Sm,
                                )
                                KButton(
                                    label = stringResource(R.string.prod_invite_share_link),
                                    onClick = {
                                        val intent = Intent(Intent.ACTION_SEND)
                                            .setType("text/plain")
                                            .putExtra(Intent.EXTRA_TEXT, serverShareUrl)
                                        shareLauncher.launch(Intent.createChooser(intent, shareTitle))
                                    },
                                    variant = KButtonVariant.Secondary,
                                    size = KButtonSize.Sm,
                                )
                            }
                        } else {
                            Text(
                                text = stringResource(R.string.prod_invite_code_label),
                                style = NativeTypography.mobile.caption,
                                color = palette.ink2,
                            )
                            Text(
                                text = created.code,
                                style = NativeTypography.monoCaption,
                                color = palette.ink,
                            )
                            KButton(
                                label = stringResource(R.string.prod_invite_copy_code),
                                onClick = {
                                    copySink(created.code)
                                    copiedNoticeRes = R.string.prod_invite_code_copied
                                },
                                size = KButtonSize.Sm,
                            )
                        }
                    }
                }
            }

            KSectionHeader(stringResource(R.string.prod_invite_active_links))
            if (controller.inviteLinks.isEmpty()) {
                Text(
                    text = stringResource(R.string.prod_invite_no_links),
                    style = NativeTypography.mobile.footnote,
                    color = palette.ink2,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                    for (link in controller.inviteLinks.take(8)) {
                        KCard(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.prod_invite_uses, link.usesCount, link.maxUses),
                                        style = NativeTypography.mobile.bodyCompact,
                                        color = palette.ink,
                                    )
                                    Text(
                                        text = link.expiresAt,
                                        style = NativeTypography.mobile.caption,
                                        color = palette.ink3,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                KButton(
                                    label = stringResource(R.string.prod_invite_revoke),
                                    onClick = { controller.revokeInviteLink(organisationId, link.id) },
                                    variant = KButtonVariant.Destructive,
                                    size = KButtonSize.Sm,
                                    enabled = !controller.isBusy,
                                )
                            }
                        }
                    }
                }
            }

            if (canManageWorkspace) {
                HorizontalDivider(color = palette.borderSoft)
                KSectionHeader(stringResource(R.string.prod_invite_email_heading))
                KTextField(
                    value = emailInput,
                    onValueChange = { emailInput = it },
                    placeholder = stringResource(R.string.prod_invite_email_label),
                    contentDescription = stringResource(R.string.prod_invite_email_label),
                    clearContentDescription = stringResource(R.string.input_clear),
                    onClear = { emailInput = "" },
                )
                KButton(
                    label = stringResource(R.string.prod_invite_email_send),
                    onClick = {
                        controller.sendEmailInvitation(organisationId, emailInput, locale)
                        emailInput = ""
                    },
                    enabled = !controller.isBusy && emailInput.isNotBlank(),
                    fullWidth = true,
                )
                if (controller.orgInvitations.isNotEmpty()) {
                    KSectionHeader(stringResource(R.string.prod_invite_email_pending))
                    Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                        for (inv in controller.orgInvitations.take(8)) {
                            KCard(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                                ) {
                                    Text(
                                        text = inv.email,
                                        style = NativeTypography.mobile.bodyCompact,
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    KButton(
                                        label = stringResource(R.string.prod_invite_email_resend),
                                        onClick = { controller.resendEmailInvitation(inv.id) },
                                        variant = KButtonVariant.Secondary,
                                        size = KButtonSize.Sm,
                                        enabled = !controller.isBusy,
                                    )
                                    KButton(
                                        label = stringResource(R.string.prod_invite_revoke),
                                        onClick = { controller.revokeEmailInvitation(inv.id) },
                                        variant = KButtonVariant.Destructive,
                                        size = KButtonSize.Sm,
                                        enabled = !controller.isBusy,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            KButton(
                label = stringResource(R.string.kit_sheet_close),
                onClick = onDismiss,
                variant = KButtonVariant.Secondary,
                fullWidth = true,
            )
        }
    }
}

/**
 * Confirmation sheet for incoming workspace invite links (`/join#<code>` or `/invite/<code>`)
 * and organisation email invitations (`/invitations/accept/<org>/<slug>#<token>`).
 */
@Composable
internal fun IncomingInviteSheet(
    target: DeepLinkTarget,
    controller: ProductionInviteController,
    onDismiss: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    LaunchedEffect(target) {
        when (target) {
            is DeepLinkTarget.WorkspaceInvite -> controller.previewIncomingWorkspaceInvite(target.code)
            is DeepLinkTarget.OrgInvitation -> controller.previewIncomingOrgInvitation(target.token, target.organisationId)
            else -> Unit
        }
    }

    KSheet(
        onDismissRequest = {
            controller.clearIncomingPreview()
            onDismiss()
        },
        title = stringResource(R.string.prod_invite_incoming_title),
        skipPartiallyExpanded = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = KoderaTokens.Space.s2),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
        ) {
            controller.errorRes?.let { err ->
                KBanner(
                    message = stringResource(err),
                    tone = KBannerTone.Warn,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            when (val state = controller.incomingState) {
                IncomingInvitePreviewState.Idle, IncomingInvitePreviewState.Loading -> {
                    Text(
                        text = stringResource(R.string.prod_invite_incoming_loading),
                        style = NativeTypography.mobile.body,
                        color = palette.ink2,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                is IncomingInvitePreviewState.WorkspaceReady -> {
                    Text(
                        text = stringResource(R.string.prod_invite_incoming_summary, state.preview.organisationName),
                        style = NativeTypography.mobile.body,
                        color = palette.ink,
                    )
                    KButton(
                        label = stringResource(R.string.prod_invite_incoming_accept),
                        onClick = { controller.redeemIncomingWorkspaceInvite(state.code) },
                        enabled = !controller.isBusy,
                        fullWidth = true,
                    )
                }
                is IncomingInvitePreviewState.OrgReady -> {
                    Text(
                        text = stringResource(R.string.prod_invite_incoming_summary, state.preview.organisationName),
                        style = NativeTypography.mobile.body,
                        color = palette.ink,
                    )
                    state.preview.inviterDisplayName?.let { inviter ->
                        Text(
                            text = stringResource(R.string.prod_invite_incoming_inviter, inviter),
                            style = NativeTypography.mobile.footnote,
                            color = palette.ink2,
                        )
                    }
                    KButton(
                        label = stringResource(R.string.prod_invite_incoming_accept),
                        onClick = { controller.acceptIncomingOrgInvitation(state.token, state.expectedOrganisationId) },
                        enabled = !controller.isBusy,
                        fullWidth = true,
                    )
                }
                is IncomingInvitePreviewState.Accepted -> {
                    KBanner(
                        message = stringResource(R.string.prod_invite_incoming_accepted),
                        tone = KBannerTone.Info,
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                IncomingInvitePreviewState.Invalid -> {
                    KBanner(
                        message = stringResource(R.string.prod_invite_incoming_invalid),
                        tone = KBannerTone.Warn,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            KButton(
                label = stringResource(R.string.kit_sheet_close),
                onClick = {
                    controller.clearIncomingPreview()
                    onDismiss()
                },
                variant = KButtonVariant.Secondary,
                fullWidth = true,
            )
        }
    }
}
