package io.kodera.android.diagnostics

import io.kodera.android.session.ChannelInviteScope
import io.kodera.android.session.ChannelInviteCoordinator
import io.kodera.android.session.ChannelInviteContext
import io.kodera.android.session.ChannelInviteShareFormat
import io.kodera.android.session.ChannelInviteFailure
import io.kodera.android.session.ChannelInviteStatus
import io.kodera.android.session.ChannelInviteError

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import io.kodera.android.R
import io.kodera.android.ui.theme.CielBadgePill
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

/**
 * In-app `ModalBottomSheet` presenting canonical `matrix.to`, `matrix:r/...`, `#alias:domain`,
 * and validated `@localpart:domain` direct invitations with injectable copy callback.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ChannelInviteSheet(
    scope: ChannelInviteScope,
    coordinator: ChannelInviteCoordinator,
    context: ChannelInviteContext,
    onDismiss: () -> Unit,
    onCopyText: ((String) -> Unit)? = null,
) {
    val palette = LocalKoderaPalette.current
    val androidContext = LocalContext.current
    val clipboardLabel = stringResource(R.string.invite_clipboard_label)
    val effectiveCopySink: (String) -> Unit = onCopyText ?: { text ->
        androidContext.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(clipboardLabel, text))
    }

    var directRecipientInput by remember(scope) { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = palette.elevated,
        contentColor = palette.ink,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth()
                .padding(horizontal = KoderaTokens.Space.s6, vertical = KoderaTokens.Space.s4),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
        ) {
            Text(
                stringResource(R.string.invite_sheet_title, scope.channelName),
                style = NativeTypography.heading,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                stringResource(R.string.invite_sheet_subtitle),
                style = NativeTypography.caption,
                color = palette.ink2,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            ) {
                for (partner in FederatedMatrixPartnerClient.entries) {
                    CielBadgePill(
                        label = partner.displayName,
                        containerColor = palette.tag1Bg,
                        contentColor = palette.tag1Fg,
                    )
                }
            }

            InviteFormatRow(
                label = stringResource(R.string.invite_format_matrix_uri),
                value = scope.invitation.matrixUriString,
                actionLabel = stringResource(R.string.invite_action_copy_uri),
                onCopy = {
                    runCatching {
                        coordinator.copyInvitation(ChannelInviteShareFormat.MATRIX_URI, context, effectiveCopySink)
                    }
                },
            )

            InviteFormatRow(
                label = stringResource(R.string.invite_format_matrix_to),
                value = scope.invitation.matrixToUrlString,
                actionLabel = stringResource(R.string.invite_action_copy_web),
                onCopy = {
                    runCatching {
                        coordinator.copyInvitation(ChannelInviteShareFormat.MATRIX_TO_URL, context, effectiveCopySink)
                    }
                },
            )

            val aliasValue = scope.invitation.displayAlias ?: scope.invitation.canonicalIdentifier
            InviteFormatRow(
                label = stringResource(
                    if (scope.invitation.isSuggestedAlias) R.string.invite_format_suggested_alias
                    else R.string.invite_format_canonical_alias
                ),
                value = aliasValue,
                actionLabel = stringResource(R.string.invite_action_copy_alias),
                onCopy = {
                    runCatching {
                        coordinator.copyInvitation(ChannelInviteShareFormat.CANONICAL_ALIAS, context, effectiveCopySink)
                    }
                },
            )

            coordinator.lastCopiedFormat?.let { copiedFormat ->
                val copiedLabel = when (copiedFormat) {
                    ChannelInviteShareFormat.MATRIX_URI -> R.string.invite_copied_uri
                    ChannelInviteShareFormat.MATRIX_TO_URL -> R.string.invite_copied_web
                    ChannelInviteShareFormat.CANONICAL_ALIAS -> R.string.invite_copied_alias
                }
                Text(
                    stringResource(copiedLabel),
                    style = NativeTypography.caption,
                    color = palette.okInk,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            HorizontalDivider(color = palette.borderSoft)

            Text(
                stringResource(R.string.invite_direct_heading),
                style = NativeTypography.emphasis,
                modifier = Modifier.semantics { heading() },
            )
            OutlinedTextField(
                value = directRecipientInput,
                onValueChange = { directRecipientInput = it },
                singleLine = true,
                label = { Text(stringResource(R.string.invite_direct_label)) },
                placeholder = { Text(stringResource(R.string.invite_direct_placeholder)) },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = {
                    try {
                        coordinator.sendDirectInvite(directRecipientInput, context)
                    } catch (_: ChannelInviteFailure) {
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12),
            ) {
                Text(
                    stringResource(R.string.invite_direct_submit),
                    style = NativeTypography.emphasis,
                    color = palette.accentInk,
                )
            }

            when (val inviteStatus = coordinator.status) {
                ChannelInviteStatus.Idle -> Unit
                is ChannelInviteStatus.Sent -> Text(
                    stringResource(R.string.invite_status_sent, inviteStatus.recipient.rawValue),
                    style = NativeTypography.caption,
                    color = palette.okInk,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                is ChannelInviteStatus.Unprovisioned -> Text(
                    stringResource(R.string.invite_status_unprovisioned, inviteStatus.recipient.rawValue),
                    style = NativeTypography.caption,
                    color = palette.ink2,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                is ChannelInviteStatus.Failed -> Text(
                    stringResource(
                        if (inviteStatus.error == ChannelInviteError.INVALID_RECIPIENT) {
                            R.string.invite_status_invalid_recipient
                        } else {
                            R.string.invite_status_failed
                        }
                    ),
                    style = NativeTypography.caption,
                    color = palette.badInk,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = KoderaTokens.Space.s12),
                ) {
                    Text(stringResource(R.string.invite_action_close), style = NativeTypography.emphasis, color = palette.ink)
                }
            }
        }
    }
}

@Composable
private fun InviteFormatRow(
    label: String,
    value: String,
    actionLabel: String,
    onCopy: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1)) {
        Text(label, style = NativeTypography.caption, color = palette.ink3)
        Text(value, style = NativeTypography.monoCaption, color = palette.ink)
        OutlinedButton(
            onClick = onCopy,
            modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s10),
        ) {
            Text(actionLabel, style = NativeTypography.caption, color = palette.accentInk)
        }
    }
}

/** Interoperable federated Matrix clients highlighted on partner-facing rooms. */
enum class FederatedMatrixPartnerClient(val id: String, val displayName: String) {
    ELEMENT("element", "Element"),
    TCHAP("tchap", "Tchap"),
    CINNY("cinny", "Cinny"),
}
