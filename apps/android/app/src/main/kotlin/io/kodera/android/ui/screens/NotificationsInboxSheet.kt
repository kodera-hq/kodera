package io.kodera.android.ui.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import io.kodera.android.R
import io.kodera.android.client.CoreNotificationItem
import io.kodera.android.client.CoreNotificationKind
import io.kodera.android.client.NotificationsFailure
import io.kodera.android.client.NotificationsOutcome
import io.kodera.android.session.NotificationsActions
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KCard
import io.kodera.android.ui.kit.KListDivider
import io.kodera.android.ui.kit.KListGroup
import io.kodera.android.ui.kit.KSettingsRow
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale
import java.util.UUID

/** State belongs to the open sheet and its captured owner, never to a later session. */
private class InboxState(private val actions: NotificationsActions) {
    var active = true
    var items by mutableStateOf(emptyList<CoreNotificationItem>())
    var loaded by mutableStateOf(false)
    var loading by mutableStateOf(false)
    var marking by mutableStateOf(false)
    var hasMore by mutableStateOf(false)
    var nextCursor by mutableStateOf<String?>(null)
    var loadError by mutableStateOf<NotificationsFailure?>(null)
    var markError by mutableStateOf<NotificationsFailure?>(null)
    var confirmed by mutableStateOf(false)
    var signedOut by mutableStateOf(false)
    private var failedCursor: String? = null
    private data class Batch(val originals: List<CoreNotificationItem>, val key: String = UUID.randomUUID().toString())
    private var intention by mutableStateOf<List<Batch>?>(null)
    val idle: Boolean get() = !loading && !marking && intention == null && !signedOut
    val canRetryMark: Boolean get() = !loading && !marking && intention != null && markError?.isRetryable == true && !signedOut
    val canRetryLoad: Boolean get() = idle && loadError?.isRetryable == true

    fun load(cursor: String? = null) {
        if (!idle) return
        loading = true
        loadError = null
        markError = null
        confirmed = false
        actions.listNotifications(cursor) complete@{ result ->
            if (!active) return@complete
            loading = false
            when (result) {
                is NotificationsOutcome.Accepted -> {
                    val page = result.value
                    items = (items + page.items).distinctBy { it.id }
                    nextCursor = page.nextCursor
                    hasMore = page.hasMore
                    loaded = true
                }
                is NotificationsOutcome.Refused -> { loadError = result.failure; failedCursor = cursor }
                NotificationsOutcome.SignedOut -> signedOut = true
            }
        }
    }

    fun retryLoad() { if (canRetryLoad) load(failedCursor) }

    fun mark(unread: List<CoreNotificationItem>) {
        if (!idle || unread.isEmpty()) return
        intention = unread.filter { it.isUnread }.distinctBy { it.id }.chunked(200).map { Batch(it) }
        if (intention.isNullOrEmpty()) { intention = null; return }
        sendPending()
    }

    fun retryMark() { if (canRetryMark) sendPending() }

    private fun sendPending() {
        val pending = intention ?: return
        marking = true
        markError = null
        loadError = null
        confirmed = false
        val ids = pending.flatMap { it.originals }.map { it.id }.toSet()
        val now = Instant.now().toString()
        items = items.map { if (it.id in ids) it.copy(readAt = now) else it }
        sendNext()
    }

    private fun sendNext() {
        val pending = intention ?: return
        val batch = pending.firstOrNull() ?: run {
            intention = null
            marking = false
            confirmed = true
            return
        }
        actions.markNotificationsRead(batch.originals.map { it.id }, batch.key) complete@{ result ->
            if (!active) return@complete
            when (result) {
                is NotificationsOutcome.Accepted -> {
                    // Confirmed batches stay read even if a later batch fails.
                    intention = pending.drop(1)
                    sendNext()
                }
                else -> {
                    val originals = pending.flatMap { it.originals }.associateBy { it.id }
                    items = items.map { originals[it.id] ?: it }
                    marking = false
                    if (result is NotificationsOutcome.Refused) {
                        markError = result.failure
                        if (!result.failure.isRetryable) intention = null
                    } else {
                        signedOut = true
                        intention = null
                    }
                }
            }
        }
    }
}

@Composable
internal fun NotificationsInboxSheet(actions: NotificationsActions, onDismissRequest: () -> Unit) {
    val state = remember(actions) { InboxState(actions) }
    val palette = LocalKoderaPalette.current
    val locale = LocalConfiguration.current.locales.takeUnless { it.isEmpty }?.get(0)
    // KSheet reports a completed hide. Re-present it if dismissal raced an in-flight write.
    var presentation by remember { mutableStateOf(0) }
    DisposableEffect(state) {
        state.active = true
        onDispose { state.active = false }
    }
    LaunchedEffect(state) { state.load() }
    key(presentation) {
        KSheet(
            title = stringResource(R.string.notifications_title),
            onDismissRequest = { if (state.marking) presentation++ else onDismissRequest() },
        ) {
            if (state.loaded) KCard(Modifier.fillMaxWidth()) {
                Text(
                    stringResource(R.string.notifications_unread_count, state.items.count { it.isUnread }),
                    color = palette.ink, style = NativeTypography.mobile.headline,
                )
                Text(stringResource(R.string.notifications_loaded_scope), color = palette.ink2, style = NativeTypography.mobile.footnote)
                KButton(
                    stringResource(R.string.notifications_mark_all), { state.mark(state.items.filter { it.isUnread }) },
                    enabled = state.idle && state.items.any { it.isUnread }, loading = state.marking, fullWidth = true,
                )
            }
            if (state.loading) Text(
                stringResource(R.string.notifications_loading), color = palette.ink2,
                style = NativeTypography.mobile.body, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (state.loadError != null || state.markError != null || state.signedOut) {
                KBanner(
                    message = stringResource(when {
                        state.signedOut -> R.string.notifications_signed_out
                        state.markError != null -> R.string.notifications_mark_error
                        else -> R.string.notifications_load_error
                    }),
                    tone = KBannerTone.Warn,
                    modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                )
                if (state.markError?.isRetryable == true) KButton(
                    stringResource(R.string.notifications_retry), state::retryMark,
                    enabled = state.canRetryMark, variant = KButtonVariant.Secondary, fullWidth = true,
                )
                if (state.loadError?.isRetryable == true) KButton(
                    stringResource(R.string.notifications_retry), state::retryLoad,
                    enabled = state.canRetryLoad, variant = KButtonVariant.Secondary, fullWidth = true,
                )
            }
            if (state.confirmed) KBanner(
                stringResource(R.string.notifications_marked_read), KBannerTone.Ok,
                Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (state.items.isNotEmpty()) KListGroup {
                state.items.forEachIndexed { index, item ->
                    if (index > 0) KListDivider()
                    val (title, subtitle) = when (item.kind) {
                        CoreNotificationKind.Mention -> R.string.notifications_mention_title to R.string.notifications_mention_subtitle
                        CoreNotificationKind.Invitation -> R.string.notifications_invitation_title to R.string.notifications_invitation_subtitle
                        CoreNotificationKind.Moderation -> R.string.notifications_moderation_title to R.string.notifications_moderation_subtitle
                        CoreNotificationKind.Document -> R.string.notifications_document_title to R.string.notifications_document_subtitle
                        CoreNotificationKind.Reminder -> R.string.notifications_reminder_title to R.string.notifications_reminder_subtitle
                    }
                    KSettingsRow(
                        title = stringResource(title),
                        subtitle = stringResource(subtitle) + "\n" + notificationTime(item.createdAt, locale),
                        value = if (item.isUnread) stringResource(R.string.notifications_unread) else null,
                        enabled = state.idle,
                        onClick = if (item.isUnread) ({ state.mark(listOf(item)) }) else null,
                    )
                }
            }
            if (state.loaded && state.items.isEmpty() && !(state.hasMore && state.nextCursor != null)) {
                Text(stringResource(R.string.notifications_empty), color = palette.ink2, style = NativeTypography.mobile.body)
            }
            if (state.hasMore && state.nextCursor != null && state.loadError == null) KButton(
                stringResource(R.string.notifications_load_more), { state.load(state.nextCursor) },
                enabled = state.idle, variant = KButtonVariant.Secondary, fullWidth = true,
            )
        }
    }
}

/** Calendar and offset ranges were checked by the client, including offsets beyond ZoneOffset's range. */
internal fun notificationTime(value: String, locale: Locale?): String {
    val local = LocalDateTime.parse(value.take(19))
    val offset = if (value.endsWith('Z')) 0 else value.takeLast(6).let {
        val seconds = it.substring(1, 3).toInt() * 3600 + it.substring(4, 6).toInt() * 60
        if (it[0] == '-') -seconds else seconds
    }
    val instant = Instant.ofEpochSecond(local.toEpochSecond(ZoneOffset.UTC) - offset)
    return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale ?: Locale.getDefault())
        .format(Date.from(instant))
}
