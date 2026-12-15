package io.kodera.android.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.kodera.android.R
import io.kodera.android.settings.ThemePreference
import io.kodera.android.settings.UiPreferencesStore
import io.kodera.android.ui.kit.KAvatar
import io.kodera.android.ui.kit.KAvatarSize
import io.kodera.android.ui.kit.KCard
import io.kodera.android.ui.kit.KListDivider
import io.kodera.android.ui.kit.KListGroup
import io.kodera.android.ui.kit.KSettingsRow
import io.kodera.android.ui.kit.KSettingsRowAccessory
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.kit.KUnreadDot
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.LocalUiPreferences
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

@StringRes
internal fun ThemePreference.labelResId(): Int = when (this) {
    ThemePreference.DARK -> R.string.appearance_dark
    ThemePreference.BLACK -> R.string.appearance_black
    ThemePreference.LIGHT -> R.string.appearance_light
    ThemePreference.SYSTEM -> R.string.appearance_system
}

@Composable
internal fun AppearanceSheet(
    onDismissRequest: () -> Unit,
    uiPreferences: UiPreferencesStore? = LocalUiPreferences.current,
) {
    val store = uiPreferences ?: return
    KSheet(
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.appearance_title),
        skipPartiallyExpanded = true,
    ) {
        AppearanceContent(store)
    }
}

@Composable
internal fun AppearanceContent(uiPreferences: UiPreferencesStore) {
    val selected by uiPreferences.themePreference.collectAsState()
    AppearancePreview()
    KListGroup {
        ThemePreference.entries.forEachIndexed { index, option ->
            if (index > 0) KListDivider()
            KSettingsRow(
                title = stringResource(option.labelResId()),
                subtitle = when (option) {
                    ThemePreference.BLACK -> stringResource(R.string.appearance_black_hint)
                    ThemePreference.SYSTEM -> stringResource(R.string.appearance_system_hint)
                    ThemePreference.DARK, ThemePreference.LIGHT -> null
                },
                accessory = if (selected == option) KSettingsRowAccessory.Checkmark else KSettingsRowAccessory.None,
                onClick = { uiPreferences.setThemePreference(option) },
            )
        }
    }
}

@Composable
private fun AppearancePreview() {
    val palette = LocalKoderaPalette.current
    val channel = stringResource(R.string.appearance_preview_channel)
    KCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .background(palette.page, RoundedCornerShape(KoderaTokens.Radius.md))
                .padding(KoderaTokens.Space.s3),
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KAvatar(name = channel, size = KAvatarSize.Md, decorative = true)
            Column(modifier = Modifier.weight(1f)) {
                Text(channel, color = palette.ink, style = NativeTypography.mobile.headline)
                Text(
                    stringResource(R.string.appearance_preview_hint),
                    color = palette.ink3,
                    style = NativeTypography.mobile.footnote,
                )
            }
            KUnreadDot(contentDescription = stringResource(R.string.kit_channel_unread))
        }
    }
}
