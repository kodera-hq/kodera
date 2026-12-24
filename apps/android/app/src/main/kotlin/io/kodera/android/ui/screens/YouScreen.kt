package io.kodera.android.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import io.kodera.android.BuildConfig
import io.kodera.android.R
import io.kodera.android.client.AccountDeletionReceipt
import io.kodera.android.client.SafetyOutcome
import io.kodera.android.confidential.backup.KeyBackupEntryGate
import io.kodera.android.confidential.backup.KeyBackupModel
import io.kodera.android.diagnostics.DeveloperDiagnostics
import io.kodera.android.session.BlockedMembersController
import io.kodera.android.session.MemberState
import io.kodera.android.session.NotificationsActions
import io.kodera.android.session.ProfileSection
import io.kodera.android.session.SessionController
import io.kodera.android.session.profileSections
import io.kodera.android.settings.ThemePreference
import io.kodera.android.settings.UiPreferencesStore
import io.kodera.android.ui.kit.KAvatar
import io.kodera.android.ui.kit.KAvatarSize
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KCard
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KListDivider
import io.kodera.android.ui.kit.KListGroup
import io.kodera.android.ui.kit.KSettingsRow
import io.kodera.android.ui.kit.KSettingsRowAccessory
import io.kodera.android.ui.kit.KSettingsRowRole
import io.kodera.android.ui.kit.KSkeleton
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.LocalUiPreferences
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

internal fun resolveKeyBackupEntryFactory(
    requested: (() -> KeyBackupModel?)?,
): (() -> KeyBackupModel?)? = if (BuildConfig.DEBUG) requested else null

@Composable
internal fun YouScreen(
    member: MemberState,
    onRetry: () -> Unit,
    onCheckAgain: () -> Unit,
    onSignOut: () -> Unit,
    onSignOutWorkspace: (() -> Unit)? = null,
    @StringRes workspaceSignOutNotice: Int? = null,
    onDiagnostics: () -> Unit = {},
    uiPreferences: UiPreferencesStore? = LocalUiPreferences.current,
    onRequestAccountDeletion: ((String?, String, (SafetyOutcome<AccountDeletionReceipt>) -> Unit) -> Unit)? = null,
    notificationsActions: NotificationsActions? = remember(member) { SessionController.notificationsActions(member) },
    keyBackupModelFactory: (() -> KeyBackupModel?)? = if (BuildConfig.DEBUG) KeyBackupEntryGate.currentFactory() else null,
    blockedMembers: BlockedMembersController? = null,
) {
    // REL-10: key backup entry point is unconditionally hidden in Release builds.
    val effectiveKeyBackupFactory = resolveKeyBackupEntryFactory(keyBackupModelFactory)
    var inboxActions by remember(member) { mutableStateOf<NotificationsActions?>(null) }
    var activeKeyBackupModel by remember(member) { mutableStateOf<KeyBackupModel?>(null) }
    val palette = LocalKoderaPalette.current
    val theme = uiPreferences?.themePreference?.collectAsState()?.value ?: ThemePreference.Default
    var appearanceOpen by rememberSaveable { mutableStateOf(false) }
    var deletionOpen by rememberSaveable { mutableStateOf(false) }
    var blockedMembersOpen by rememberSaveable { mutableStateOf(false) }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.widthIn(max = KoderaTokens.Space.shellDocumentMinWidth).fillMaxWidth()
                .verticalScroll(rememberScrollState()).padding(KoderaTokens.Space.s4),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s6),
        ) {
            for (section in profileSections()) {
                when (section) {
                    ProfileSection.TITLE -> Text(
                        stringResource(R.string.session_title),
                        modifier = Modifier.semantics { heading() },
                        color = palette.ink,
                        style = NativeTypography.title,
                    )
                    ProfileSection.MEMBER -> YouIdentity(member, onRetry, onCheckAgain)
                    ProfileSection.PREFERENCES -> KListGroup(header = stringResource(R.string.you_preferences)) {
                        KSettingsRow(
                            title = stringResource(R.string.appearance_title),
                            value = stringResource(theme.labelResId()),
                            icon = KIconName.Settings,
                            accessory = KSettingsRowAccessory.Chevron,
                            enabled = uiPreferences != null,
                            onClick = { appearanceOpen = true },
                        )
                        if (notificationsActions != null) {
                            KListDivider()
                            KSettingsRow(
                                title = stringResource(R.string.notifications_title),
                                accessory = KSettingsRowAccessory.Chevron,
                                onClick = { inboxActions = notificationsActions },
                            )
                        }
                        if (blockedMembers != null) {
                            KListDivider()
                            KSettingsRow(
                                title = stringResource(R.string.safety_blocked_users),
                                accessory = KSettingsRowAccessory.Chevron,
                                onClick = { blockedMembersOpen = true },
                            )
                        }
                        if (effectiveKeyBackupFactory != null) {
                            KListDivider()
                            KSettingsRow(
                                title = stringResource(R.string.key_backup_title),
                                accessory = KSettingsRowAccessory.Chevron,
                                onClick = {
                                    activeKeyBackupModel = effectiveKeyBackupFactory.invoke()
                                },
                            )
                        }
                    }
                    ProfileSection.SIGN_OUT -> YouAccount(onSignOut, onSignOutWorkspace, workspaceSignOutNotice,
                        onRequestAccountDeletion?.let { { deletionOpen = true } })
                    ProfileSection.DIAGNOSTICS -> DeveloperDiagnostics.Row(onDiagnostics)
                }
            }
        }
    }

    if (deletionOpen && onRequestAccountDeletion != null) {
        AccountDeletionSheet(onDismissRequest = { deletionOpen = false }, onSubmit = onRequestAccountDeletion)
    }
    if (blockedMembersOpen && blockedMembers != null) {
        BlockedMembersSheet(blockedMembers, onDismissRequest = { blockedMembersOpen = false })
    }
    inboxActions?.let { captured ->
        NotificationsInboxSheet(captured, onDismissRequest = { inboxActions = null })
    }
    if (BuildConfig.DEBUG) {
        activeKeyBackupModel?.let { backupModel ->
            KeyBackupSheet(
                model = backupModel,
                onDismissRequest = { activeKeyBackupModel = null },
            )
        }
    }
    if (appearanceOpen) {
        AppearanceSheet(onDismissRequest = { appearanceOpen = false }, uiPreferences = uiPreferences)
    }
}

@Composable
private fun YouIdentity(member: MemberState, onRetry: () -> Unit, onCheckAgain: () -> Unit) {
    val palette = LocalKoderaPalette.current
    KCard(modifier = Modifier.fillMaxWidth()) {
        when (member) {
            MemberState.Loading -> {
                KSkeleton(
                    width = KAvatarSize.Xl.dp,
                    height = KAvatarSize.Xl.dp,
                    cornerRadius = KoderaTokens.Radius.full,
                )
                Text(
                    stringResource(R.string.session_loading),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = palette.ink2,
                    style = NativeTypography.mobile.body,
                )
            }
            is MemberState.Loaded -> Row(
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val displayName = member.name
                KAvatar(name = displayName, identity = displayName, size = KAvatarSize.Xl, decorative = true)
                Column(modifier = Modifier.weight(1f)) {
                    Text(displayName, style = NativeTypography.mobile.title)
                    if (!member.organisation.isNullOrBlank()) {
                        Text(member.organisation, color = palette.ink2, style = NativeTypography.mobile.body)
                    }
                }
            }
            MemberState.CoreUnavailable -> {
                KBanner(stringResource(R.string.session_core_unavailable), KBannerTone.Warn, Modifier.fillMaxWidth())
                KButton(stringResource(R.string.session_retry), onRetry, variant = KButtonVariant.Secondary, fullWidth = true)
            }
            MemberState.NoOrganisationYet -> {
                KBanner(
                    tone = KBannerTone.Info,
                    message = stringResource(R.string.session_no_organisation),
                    modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                )
                KButton(stringResource(R.string.session_check_again), onCheckAgain, variant = KButtonVariant.Secondary, fullWidth = true)
            }
        }
    }
}

@Composable
private fun YouAccount(onSignOut: () -> Unit, onSignOutWorkspace: (() -> Unit)?, @StringRes notice: Int?,
    onDeleteAccount: (() -> Unit)? = null) {
    KListGroup(header = stringResource(R.string.you_account)) {
        if (onSignOutWorkspace != null) {
            KSettingsRow(
                title = stringResource(R.string.workspace_sign_out),
                role = KSettingsRowRole.Destructive,
                onClick = onSignOutWorkspace,
            )
        }
        if (notice != null) {
            KBanner(
                tone = KBannerTone.Info,
                message = stringResource(notice),
                modifier = Modifier.fillMaxWidth().padding(KoderaTokens.Space.s3)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (onSignOutWorkspace != null || notice != null) KListDivider()
        KSettingsRow(
            title = stringResource(R.string.session_sign_out),
            subtitle = stringResource(R.string.session_sign_out_hint),
            role = KSettingsRowRole.Destructive,
            onClick = onSignOut,
        )
        if (onDeleteAccount != null) {
            KListDivider()
            KSettingsRow(title = stringResource(R.string.safety_delete_account),
                role = KSettingsRowRole.Destructive, onClick = onDeleteAccount)
        }
    }
}
