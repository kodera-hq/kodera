package io.kodera.android.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.kodera.android.R
import io.kodera.android.client.MatrixTimelineMessage
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.domain.DirectSummary
import io.kodera.android.domain.MessageSearchMatcher
import io.kodera.android.domain.SearchableMessage
import io.kodera.android.ui.kit.KAvatar
import io.kodera.android.ui.kit.KAvatarSize
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KIcon
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KIconSize
import io.kodera.android.ui.kit.KSectionHeader
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.kit.KTextField
import io.kodera.android.ui.kit.kHitTarget
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

/** One cached message hit surfaced in Workspace Search (`B7`), strictly local-only. */
internal data class WorkspaceMessageSearchHit(
    val scopeKey: String,
    val title: String,
    val isDirect: Boolean,
    val channel: WorkspaceChannel?,
    val direct: DirectSummary?,
    val message: MatrixTimelineMessage,
)

/**
 * Global Workspace Search sheet (`B7`):
 * Searches workspace channels, direct conversations, and locally loaded/cached timelines
 * using [MessageSearchMatcher] (NFD diacritic folding, multi-term AND, redacted excluded).
 * Confidential rooms are strictly local-only over in-memory decrypted history — never server-queried.
 */
@Composable
internal fun WorkspaceSearchSheet(
    channels: List<WorkspaceChannel>,
    directs: List<DirectSummary>,
    cachedMessagesByScope: Map<String, List<MatrixTimelineMessage>>,
    organisationId: String?,
    isScopePlaintextAllowed: (String, Boolean?) -> Boolean = { _, isConfidential -> isConfidential != true },
    onSelectChannel: (WorkspaceChannel) -> Unit,
    onSelectDirect: (DirectSummary) -> Unit,
    onSelectMessageHit: (WorkspaceMessageSearchHit) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    var query by rememberSaveable { mutableStateOf("") }
    val terms = remember(query) { MessageSearchMatcher.queryTerms(query) }

    val matchedChannels = remember(channels, terms) {
        if (terms.isEmpty()) emptyList()
        else channels.filter { ch ->
            val hay = MessageSearchMatcher.foldForSearch("${ch.name} ${ch.topic}")
            terms.all { hay.contains(it) }
        }
    }

    val matchedDirects = remember(directs, terms, organisationId, isScopePlaintextAllowed) {
        if (terms.isEmpty()) emptyList()
        else directs.filter { dm ->
            val previewAllowed = organisationId != null && isScopePlaintextAllowed("$organisationId:dm:${dm.roomId}", null)
            val safePreview = if (previewAllowed) dm.lastPreview.orEmpty() else ""
            val hay = MessageSearchMatcher.foldForSearch("${dm.name} $safePreview")
            terms.all { hay.contains(it) }
        }
    }

    val messageResult = remember(channels, directs, cachedMessagesByScope, organisationId, query, isScopePlaintextAllowed) {
        if (terms.isEmpty() || organisationId == null) {
            io.kodera.android.domain.MessageSearchResult<WorkspaceMessageSearchHit>(emptyList(), false)
        } else {
            val channelByKey = channels.associateBy { "$organisationId:${it.id}" }
            val directByKey = directs.associateBy { "$organisationId:dm:${it.roomId}" }
            val allHits = ArrayList<WorkspaceMessageSearchHit>()
            for ((scopeKey, msgs) in cachedMessagesByScope) {
                val ch = channelByKey[scopeKey]
                val dm = directByKey[scopeKey]
                if (ch == null && dm == null) continue
                if (!isScopePlaintextAllowed(scopeKey, ch?.isConfidential)) continue
                val title = ch?.let { "#${it.name}" } ?: dm?.name ?: continue
                for (msg in msgs) {
                    allHits.add(
                        WorkspaceMessageSearchHit(
                            scopeKey = scopeKey,
                            title = title,
                            isDirect = dm != null,
                            channel = ch,
                            direct = dm,
                            message = msg,
                        )
                    )
                }
            }
            allHits.sortBy { it.message.originServerTs }
            MessageSearchMatcher.searchMessages(allHits, query) { hit ->
                SearchableMessage(
                    key = hit.message.key,
                    eventId = hit.message.eventId,
                    senderDisplayName = hit.message.senderDisplayName,
                    body = hit.message.body,
                    attachmentFilenames = hit.message.attachments.map { it.filename },
                    originServerTs = hit.message.originServerTs,
                    isRedacted = hit.message.isRedacted,
                )
            }
        }
    }

    KSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.search_workspace_title),
        skipPartiallyExpanded = true,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
        ) {
            KTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = stringResource(R.string.search_workspace_placeholder),
                contentDescription = stringResource(R.string.search_workspace_placeholder),
                clearContentDescription = stringResource(R.string.input_clear),
                onClear = { query = "" },
            )
            Text(
                text = stringResource(
                    if (terms.isEmpty()) R.string.search_min_query_hint else R.string.search_local_only_hint
                ),
                style = NativeTypography.mobile.caption,
                color = palette.ink3,
            )

            if (terms.isNotEmpty()) {
                val hasAny = matchedChannels.isNotEmpty() || matchedDirects.isNotEmpty() || messageResult.messages.isNotEmpty()
                if (!hasAny) {
                    Text(
                        text = stringResource(R.string.search_no_results),
                        style = NativeTypography.mobile.body,
                        color = palette.ink2,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp),
                        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
                    ) {
                        if (matchedChannels.isNotEmpty()) {
                            item(key = "hdr:channels") {
                                KSectionHeader(stringResource(R.string.search_section_channels))
                            }
                            items(matchedChannels, key = { "ch:${it.id}" }) { ch ->
                                SearchResultRow(
                                    title = ch.name,
                                    subtitle = ch.topic.takeIf { it.isNotBlank() },
                                    leading = {
                                        KIcon(KIconName.Hash, contentDescription = null, size = KIconSize.Sm, tint = palette.ink3)
                                    },
                                    onClick = {
                                        onDismiss()
                                        onSelectChannel(ch)
                                    },
                                )
                            }
                        }
                        if (matchedDirects.isNotEmpty()) {
                            item(key = "hdr:directs") {
                                KSectionHeader(stringResource(R.string.search_section_directs))
                            }
                            items(matchedDirects, key = { "dm:${it.roomId}" }) { dm ->
                                val previewAllowed = organisationId != null &&
                                    isScopePlaintextAllowed("$organisationId:dm:${dm.roomId}", null)
                                SearchResultRow(
                                    title = dm.name,
                                    subtitle = if (previewAllowed) dm.lastPreview?.let { MessageSearchMatcher.excerptOf(it, 96) } else null,
                                    leading = {
                                        KAvatar(name = dm.name, identity = dm.roomId, size = KAvatarSize.Sm, decorative = true)
                                    },
                                    onClick = {
                                        onDismiss()
                                        onSelectDirect(dm)
                                    },
                                )
                            }
                        }
                        if (messageResult.messages.isNotEmpty()) {
                            item(key = "hdr:messages") {
                                KSectionHeader(stringResource(R.string.search_section_messages))
                            }
                            items(messageResult.messages, key = { "msg:${it.scopeKey}:${it.message.key}" }) { hit ->
                                val previewBody = hit.message.body.ifBlank {
                                    hit.message.attachments.joinToString(", ") { it.filename }
                                }
                                SearchResultRow(
                                    title = "${hit.message.senderDisplayName} · ${hit.title}",
                                    subtitle = MessageSearchMatcher.excerptOf(previewBody),
                                    leading = {
                                        KIcon(KIconName.Chat, contentDescription = null, size = KIconSize.Sm, tint = palette.ink3)
                                    },
                                    onClick = {
                                        onDismiss()
                                        onSelectMessageHit(hit)
                                    },
                                )
                            }
                            if (messageResult.more) {
                                item(key = "hdr:more") {
                                    Text(
                                        text = stringResource(R.string.search_more_results),
                                        style = NativeTypography.mobile.caption,
                                        color = palette.ink3,
                                        modifier = Modifier.padding(vertical = KoderaTokens.Space.s2),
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

@Composable
private fun SearchResultRow(
    title: String,
    subtitle: String?,
    leading: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val shape = RoundedCornerShape(KoderaTokens.Radius.sm)
    Surface(
        color = palette.surface,
        shape = shape,
        modifier = Modifier
            .fillMaxWidth()
            .kHitTarget()
            .clip(shape)
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s2),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
        ) {
            leading()
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = NativeTypography.mobile.bodyCompact,
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = NativeTypography.mobile.footnote,
                        color = palette.ink2,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
