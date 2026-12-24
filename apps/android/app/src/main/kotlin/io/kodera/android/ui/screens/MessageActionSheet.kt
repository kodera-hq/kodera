package io.kodera.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import io.kodera.android.R
import io.kodera.android.client.MatrixTimelineMessage
import io.kodera.android.client.SafetyFailure
import io.kodera.android.client.SafetyOutcome
import io.kodera.android.domain.ReactionKeyValidator
import io.kodera.android.session.BlockMemberAction
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KListDivider
import io.kodera.android.ui.kit.KListGroup
import io.kodera.android.ui.kit.KSettingsRow
import io.kodera.android.ui.kit.KSettingsRowRole
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.kit.kHitTarget
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

@Composable
internal fun MessageActionSheet(
    message: MatrixTimelineMessage,
    canReact: Boolean,
    onSelectEmoji: (String) -> Unit,
    onReply: (() -> Unit)?,
    onCopyText: (() -> Unit)?,
    onShare: () -> Unit,
    onDismiss: () -> Unit,
    // Supplied only when the host has verified the target Core membership and bound it to this event.
    onReport: ReportMessageSubmission? = LocalSafetyReportActions.current?.submission?.invoke(message),
    // Same rule as reporting: null unless the sender is a verified member of this organisation.
    onBlock: BlockMemberAction? = LocalSafetyReportActions.current?.block?.invoke(message),
) {
    val safetyReportActions = LocalSafetyReportActions.current
    var reportOpen by rememberSaveable(message.key) { mutableStateOf(false) }
    var activeReportSubmission by remember(message.key) { mutableStateOf(onReport.takeIf { reportOpen }) }
    if (reportOpen) {
        // A restored sheet still observes its saved attempt if this message was redacted meanwhile.
        ReportMessageSheet(onDismissRequest = onDismiss, onSubmit = activeReportSubmission ?: { _, _, completion ->
            completion(SafetyOutcome.Refused(SafetyFailure.Forbidden))
        })
        return
    }
    var blockOpen by rememberSaveable(message.key) { mutableStateOf(false) }
    // Only the current action is ever used: one kept from before could belong to a list that is gone.
    LaunchedEffect(onBlock == null) {
        if (onBlock == null) blockOpen = false
    }
    if (blockOpen && onBlock != null) {
        BlockMemberSheet(onBlock, onDismissRequest = onDismiss)
        return
    }
    LaunchedEffect(safetyReportActions, message.key, message.eventId, message.sender) {
        safetyReportActions?.prepare?.invoke(message)
    }
    val palette = LocalKoderaPalette.current
    fun select(action: () -> Unit) {
        action()
        onDismiss()
    }

    KSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.conversation_message_actions),
        subtitle = message.senderDisplayName,
        skipPartiallyExpanded = true,
    ) {
        if (canReact) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            ) {
                for (emoji in ReactionKeyValidator.QUICK_PALETTE) {
                    Box(
                        modifier = Modifier.kHitTarget().clip(CircleShape).background(palette.muted)
                            .clickable(role = Role.Button) { select { onSelectEmoji(emoji) } },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            emoji, style = NativeTypography.mobile.body,
                            modifier = Modifier.clearAndSetSemantics { contentDescription = emoji },
                        )
                    }
                }
            }
        }
        KListGroup {
            if (onReply != null) {
                KSettingsRow(stringResource(R.string.conversation_reply_action), icon = KIconName.Reply,
                    onClick = { select(onReply) })
                KListDivider()
            }
            if (onCopyText != null) {
                KSettingsRow(stringResource(R.string.conversation_copy_action), icon = KIconName.Copy,
                    onClick = { select(onCopyText) })
                KListDivider()
            }
            KSettingsRow(stringResource(R.string.conversation_share_action), icon = KIconName.ChevronRight,
                onClick = { select(onShare) })
            if (onReport != null) {
                KListDivider()
                KSettingsRow(stringResource(R.string.safety_report_message), onClick = {
                    activeReportSubmission = onReport
                    reportOpen = true
                })
            }
            if (onBlock != null && !onBlock.isBlocked) {
                KListDivider()
                KSettingsRow(stringResource(R.string.safety_block_user), role = KSettingsRowRole.Destructive,
                    onClick = { blockOpen = true })
            }
        }
    }
}
