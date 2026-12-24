package io.kodera.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import io.kodera.android.R
import io.kodera.android.client.AccountDeletionReceipt
import io.kodera.android.client.AccountDeletionStatus
import io.kodera.android.client.AbuseReportReceipt
import io.kodera.android.client.SafetyFailure
import io.kodera.android.client.TransportFailure
import io.kodera.android.client.SafetyOutcome
import io.kodera.android.client.MatrixTimelineMessage
import io.kodera.android.session.BlockMemberAction
import io.kodera.android.session.BlockedMembersController
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KCard
import io.kodera.android.ui.kit.KListDivider
import io.kodera.android.ui.kit.KListGroup
import io.kodera.android.ui.kit.KSettingsRow
import io.kodera.android.ui.kit.KSettingsRowAccessory
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.kit.KTextField
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens
import java.util.UUID

internal typealias ReportMessageSubmission = (String, String, (SafetyOutcome<AbuseReportReceipt>) -> Unit) -> Unit
internal class SafetyReportActions(
    val submission: (MatrixTimelineMessage) -> ReportMessageSubmission?,
    val prepare: ((MatrixTimelineMessage) -> Unit)? = null,
    val block: ((MatrixTimelineMessage) -> BlockMemberAction?)? = null,
)
internal val LocalSafetyReportActions = staticCompositionLocalOf<SafetyReportActions?> { null }

/** A null outcome denotes an active attempt; results remain observable until an explicit retry. */
internal class SafetyAttemptState<out T>(val outcome: SafetyOutcome<T>? = null)
internal val LocalAccountDeletionAttempts =
    staticCompositionLocalOf<((String) -> SafetyAttemptState<AccountDeletionReceipt>?)?> { null }
internal val LocalAbuseReportAttempts =
    staticCompositionLocalOf<((String) -> SafetyAttemptState<AbuseReportReceipt>?)?> { null }

@Composable
internal fun AccountDeletionSheet(
    onDismissRequest: () -> Unit,
    onSubmit: (String?, String, (SafetyOutcome<AccountDeletionReceipt>) -> Unit) -> Unit,
) {
    val palette = LocalKoderaPalette.current
    var reason by rememberSaveable { mutableStateOf("") }
    var confirmed by rememberSaveable { mutableStateOf(false) }
    var submittedReason by rememberSaveable { mutableStateOf<String?>(null) }
    var idempotencyKey by rememberSaveable { mutableStateOf<String?>(null) }
    var localBusy by remember { mutableStateOf(false) }
    var error by rememberSaveable(stateSaver = SafetyFailureSaver) { mutableStateOf<SafetyFailure?>(null) }
    val attempts = LocalAccountDeletionAttempts.current
    val attempt = idempotencyKey?.let { attempts?.invoke(it) }
    val busy = attempt?.let { it.outcome == null } ?: localBusy
    fun receive(outcome: SafetyOutcome<AccountDeletionReceipt>) {
        localBusy = false
        when (outcome) {
            is SafetyOutcome.Accepted -> if (outcome.receipt.status == AccountDeletionStatus.Failed)
                error = SafetyFailure.Rejected else onDismissRequest()
            is SafetyOutcome.Refused -> error = outcome.error
            SafetyOutcome.SignedOut -> onDismissRequest()
        }
    }
    LaunchedEffect(attempt) { attempt?.outcome?.let(::receive) }
    val editable = idempotencyKey == null
    val dismiss = { if (!busy) onDismissRequest() }
    KSheet(onDismissRequest = dismiss, title = stringResource(R.string.safety_delete_account), skipPartiallyExpanded = true) {
        KBanner(stringResource(R.string.safety_deletion_warning), KBannerTone.Warn, Modifier.fillMaxWidth())
        KCard(modifier = Modifier.fillMaxWidth()) {
            KTextField(reason, { if (editable) reason = it }, label = stringResource(R.string.safety_optional_reason),
                enabled = editable, singleLine = false, modifier = Modifier.fillMaxWidth())
            Text(stringResource(R.string.safety_reason_limit), color = palette.ink2, style = NativeTypography.mobile.footnote)
            Row(modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Mobile.HitTarget.minimum)
                .toggleable(value = confirmed, enabled = editable,
                role = Role.Checkbox, onValueChange = { confirmed = it }),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                Checkbox(checked = confirmed, onCheckedChange = null, enabled = editable,
                    colors = CheckboxDefaults.colors(checkedColor = palette.action, uncheckedColor = palette.ink2,
                        checkmarkColor = palette.surface, disabledCheckedColor = palette.ink3,
                        disabledUncheckedColor = palette.border))
                Text(stringResource(R.string.safety_deletion_confirmation), color = palette.ink,
                    style = NativeTypography.mobile.body, modifier = Modifier.weight(1f))
            }
        }
        SafetyError(error)
        if (error?.isRetryable == false) {
            KButton(stringResource(R.string.kit_sheet_close), dismiss, fullWidth = true)
        } else {
            KButton(stringResource(if (idempotencyKey == null) R.string.safety_delete_account else R.string.session_retry),
                onClick = {
                    if (!busy && confirmed) {
                        if (idempotencyKey == null) {
                            submittedReason = reason.trim().takeIf { it.isNotEmpty() }
                            idempotencyKey = UUID.randomUUID().toString()
                        }
                        error = null
                        localBusy = true
                        val key = requireNotNull(idempotencyKey)
                        val previousAttempt = attempts?.invoke(key)
                        onSubmit(submittedReason, key) { outcome ->
                            // Controller-backed sheets consume snapshot state; direct hosts use this callback.
                            if (attempts?.invoke(key) === previousAttempt) receive(outcome)
                        }
                    }
                }, variant = KButtonVariant.Destructive, loading = busy,
                enabled = confirmed && (idempotencyKey != null || reason.trim().codePointCount(0, reason.trim().length) <= 500),
                fullWidth = true)
            KButton(stringResource(R.string.kit_sheet_close), dismiss, variant = KButtonVariant.Secondary,
                enabled = !busy, fullWidth = true)
        }
    }
}

private enum class ReportReason(val label: Int) {
    Spam(R.string.safety_reason_spam), Harassment(R.string.safety_reason_harassment),
    Inappropriate(R.string.safety_reason_inappropriate), Other(R.string.safety_reason_other),
}

/** The callback already binds a verified membership and the chosen message; this UI derives neither. */
@Composable
internal fun ReportMessageSheet(
    onDismissRequest: () -> Unit,
    onSubmit: (String, String, (SafetyOutcome<AbuseReportReceipt>) -> Unit) -> Unit,
) {
    var choice by rememberSaveable { mutableStateOf(ReportReason.Spam.name) }
    var note by rememberSaveable { mutableStateOf("") }
    var submittedReason by rememberSaveable { mutableStateOf<String?>(null) }
    var idempotencyKey by rememberSaveable { mutableStateOf<String?>(null) }
    var localBusy by remember { mutableStateOf(false) }
    var sent by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable(stateSaver = SafetyFailureSaver) { mutableStateOf<SafetyFailure?>(null) }
    val attempts = LocalAbuseReportAttempts.current
    val attempt = idempotencyKey?.let { attempts?.invoke(it) }
    val busy = attempt?.let { it.outcome == null } ?: localBusy
    fun receive(outcome: SafetyOutcome<AbuseReportReceipt>) {
        localBusy = false
        when (outcome) {
            is SafetyOutcome.Accepted -> sent = true
            is SafetyOutcome.Refused -> error = outcome.error
            SafetyOutcome.SignedOut -> onDismissRequest()
        }
    }
    LaunchedEffect(attempt) { attempt?.outcome?.let(::receive) }
    val selected = ReportReason.entries.firstOrNull { it.name == choice } ?: ReportReason.Spam
    val reason = stringResource(selected.label) + note.trim().takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()
    val editable = idempotencyKey == null
    val attemptReason = submittedReason ?: reason
    val valid = (idempotencyKey != null || selected != ReportReason.Other || note.isNotBlank()) &&
        attemptReason.codePointCount(0, attemptReason.length) <= 500
    val dismiss = { if (!busy) onDismissRequest() }
    KSheet(onDismissRequest = dismiss, title = stringResource(R.string.safety_report_message), skipPartiallyExpanded = true) {
        if (sent) {
            KBanner(stringResource(R.string.safety_report_sent), KBannerTone.Info,
                Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite })
        } else {
            KListGroup(header = stringResource(R.string.safety_report_reason)) {
                ReportReason.entries.forEachIndexed { index, option ->
                    if (index > 0) KListDivider()
                    KSettingsRow(title = stringResource(option.label), enabled = editable,
                        accessory = if (selected == option) KSettingsRowAccessory.Checkmark else KSettingsRowAccessory.None,
                        onClick = { if (editable) choice = option.name })
                }
            }
            KTextField(note, { if (editable) note = it }, enabled = editable, singleLine = false,
                label = stringResource(if (selected == ReportReason.Other) R.string.safety_required_note else R.string.safety_optional_note),
                modifier = Modifier.fillMaxWidth())
            Text(stringResource(R.string.safety_reason_limit), color = LocalKoderaPalette.current.ink2,
                style = NativeTypography.mobile.footnote)
            SafetyError(error)
        }
        if (sent || error?.isRetryable == false) {
            KButton(stringResource(R.string.kit_sheet_close), dismiss, fullWidth = true)
        } else {
            KButton(stringResource(if (idempotencyKey == null) R.string.safety_send_report else R.string.session_retry),
                onClick = {
                    if (!busy && valid) {
                        if (idempotencyKey == null) {
                            submittedReason = reason
                            idempotencyKey = UUID.randomUUID().toString()
                        }
                        error = null
                        localBusy = true
                        val key = requireNotNull(idempotencyKey)
                        val previousAttempt = attempts?.invoke(key)
                        onSubmit(requireNotNull(submittedReason), key) { outcome ->
                            if (attempts?.invoke(key) === previousAttempt) receive(outcome)
                        }
                    }
                }, loading = busy, enabled = valid, fullWidth = true)
            KButton(stringResource(R.string.kit_sheet_close), dismiss, variant = KButtonVariant.Secondary,
                enabled = !busy, fullWidth = true)
        }
    }
}

/** The action already binds a verified membership, and its state outlives this sheet and a configuration change. */
@Composable
internal fun BlockMemberSheet(action: BlockMemberAction, onDismissRequest: () -> Unit) {
    val busy = action.isBlocking
    val dismiss = {
        if (!busy) {
            action.dismissFailure()
            onDismissRequest()
        }
    }
    if (action.isBlocked) {
        LaunchedEffect(Unit) { onDismissRequest() }
        return
    }
    KSheet(onDismissRequest = dismiss, title = stringResource(R.string.safety_block_user),
        subtitle = action.displayName, skipPartiallyExpanded = true) {
        KBanner(stringResource(R.string.safety_block_explanation), KBannerTone.Info, Modifier.fillMaxWidth())
        SafetyError(action.failure)
        if (action.failure?.isRetryable == false) {
            KButton(stringResource(R.string.kit_sheet_close), dismiss, fullWidth = true)
        } else {
            KButton(stringResource(if (action.failure == null) R.string.safety_block_user else R.string.session_retry),
                onClick = { if (!busy) action.block() }, variant = KButtonVariant.Destructive, loading = busy, fullWidth = true)
            KButton(stringResource(R.string.kit_sheet_close), dismiss, variant = KButtonVariant.Secondary,
                enabled = !busy, fullWidth = true)
        }
    }
}

/** The people this person has blocked in the active organisation, and the way back for each of them. */
@Composable
internal fun BlockedMembersSheet(blocks: BlockedMembersController, onDismissRequest: () -> Unit) {
    val palette = LocalKoderaPalette.current
    val locale = LocalConfiguration.current.locales.takeUnless { it.isEmpty }?.get(0)
    LaunchedEffect(blocks) { blocks.prepareManagement() }
    KSheet(onDismissRequest = onDismissRequest, title = stringResource(R.string.safety_blocked_users),
        skipPartiallyExpanded = true) {
        val members = blocks.members
        Text(stringResource(R.string.safety_blocked_explanation), color = palette.ink2, style = NativeTypography.mobile.footnote)
        if (blocks.isLoading && members.isEmpty()) {
            Text(stringResource(R.string.safety_blocked_loading), color = palette.ink2, style = NativeTypography.mobile.body,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (blocks.loadFailure != null) {
            KBanner(stringResource(R.string.safety_blocked_load_error), KBannerTone.Warn,
                Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite })
            KButton(stringResource(R.string.session_retry), { blocks.load() }, variant = KButtonVariant.Secondary,
                loading = blocks.isLoading, fullWidth = true)
        }
        for (member in members) {
            key(member.membershipId) {
                val name = blocks.displayName(member.membershipId) ?: stringResource(R.string.safety_blocked_unnamed)
                KCard(modifier = Modifier.fillMaxWidth()) {
                    Text(name, color = palette.ink, style = NativeTypography.mobile.headline)
                    Text(stringResource(R.string.safety_blocked_since, notificationTime(member.createdAt, locale)),
                        color = palette.ink2, style = NativeTypography.mobile.footnote)
                    SafetyError(blocks.failure(member.membershipId))
                    val unblockLabel = stringResource(R.string.safety_unblock_named, name)
                    KButton(stringResource(R.string.safety_unblock), { blocks.unblock(member.membershipId) },
                        modifier = Modifier.semantics { contentDescription = unblockLabel },
                        variant = KButtonVariant.Secondary, loading = blocks.isPending(member.membershipId), fullWidth = true)
                }
            }
        }
        if (members.isEmpty() && blocks.hasLoaded && blocks.loadFailure == null) {
            Text(stringResource(R.string.safety_blocked_empty), color = palette.ink2, style = NativeTypography.mobile.body)
        }
    }
}

// A configuration change keeps terminal refusals terminal; transport details are not UI state.
private val SafetyFailureSaver = Saver<SafetyFailure?, String>(
    save = { error -> when (error) {
        null -> null
        SafetyFailure.Rejected -> "rejected"
        SafetyFailure.Forbidden -> "forbidden"
        SafetyFailure.NotFound -> "notFound"
        SafetyFailure.Conflict -> "conflict"
        SafetyFailure.Unavailable -> "unavailable"
        SafetyFailure.IdentityUnavailable -> "identityUnavailable"
        is SafetyFailure.Transport -> "transport"
        SafetyFailure.ProtocolViolation -> "protocolViolation"
    } },
    restore = { code -> when (code) {
        "rejected" -> SafetyFailure.Rejected
        "forbidden" -> SafetyFailure.Forbidden
        "notFound" -> SafetyFailure.NotFound
        "conflict" -> SafetyFailure.Conflict
        "unavailable" -> SafetyFailure.Unavailable
        "identityUnavailable" -> SafetyFailure.IdentityUnavailable
        "transport" -> SafetyFailure.Transport(TransportFailure.OTHER)
        else -> SafetyFailure.ProtocolViolation
    } },
)

@Composable
private fun SafetyError(error: SafetyFailure?) {
    if (error == null) return
    val message = when (error) {
        SafetyFailure.Rejected -> R.string.safety_rejected
        SafetyFailure.Forbidden -> R.string.safety_forbidden
        SafetyFailure.NotFound -> R.string.safety_not_found
        SafetyFailure.Conflict -> R.string.safety_conflict
        SafetyFailure.Unavailable, SafetyFailure.IdentityUnavailable, is SafetyFailure.Transport,
        SafetyFailure.ProtocolViolation -> R.string.safety_try_again
    }
    KBanner(stringResource(message), KBannerTone.Warn,
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite })
}
