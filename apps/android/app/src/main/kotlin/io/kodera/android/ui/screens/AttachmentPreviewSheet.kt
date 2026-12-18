package io.kodera.android.ui.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.kodera.android.R
import io.kodera.android.client.AttachmentDownloadMetadata
import io.kodera.android.domain.AttachmentMetadataRef
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KCard
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens
import java.util.Locale

sealed interface AttachmentPreviewState {
    val attachment: AttachmentMetadataRef
    data class Loading(override val attachment: AttachmentMetadataRef) : AttachmentPreviewState
    data class Ready(
        override val attachment: AttachmentMetadataRef,
        val metadata: AttachmentDownloadMetadata,
        val bytes: ByteArray,
    ) : AttachmentPreviewState
    data class Failed(override val attachment: AttachmentMetadataRef) : AttachmentPreviewState
}

/**
 * Native ordinary-attachment viewer (`B5`):
 * - Bounded-memory raster image bitmap preview (max 1024px edge, dark/black/light safe)
 * - File metadata, MIME label, human-readable size, loading & retry states
 * - Saves to device via Android Storage Access Framework (`CreateDocument`), with zero external URI launches
 */
@Composable
internal fun AttachmentPreviewSheet(
    state: AttachmentPreviewState,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0] ?: Locale.ROOT
    val ref = state.attachment
    var saveFeedbackRes by remember(ref.id) { mutableStateOf<Int?>(null) }
    var saveIsError by remember(ref.id) { mutableStateOf(false) }

    val coroutineScope = rememberCoroutineScope()
    val readyBytes = (state as? AttachmentPreviewState.Ready)?.bytes
    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument(ref.contentType.wireValue),
    ) { uri: Uri? ->
        val bytesToWrite = readyBytes ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        val appContext = context.applicationContext ?: context
        coroutineScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    appContext.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(bytesToWrite)
                        out.flush()
                    } != null
                }.getOrDefault(false)
            }
            saveFeedbackRes = if (saved) R.string.attachment_preview_saved else R.string.attachment_preview_save_error
            saveIsError = !saved
        }
    }

    var decodedBitmap by remember(readyBytes, ref.contentType) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(readyBytes, ref.contentType) {
        decodedBitmap = if (readyBytes != null && ref.contentType.isRasterImage) {
            withContext(Dispatchers.IO) {
                decodeBoundedBitmap(readyBytes, maxEdgePx = 1024)
            }
        } else {
            null
        }
    }

    KSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.attachment_preview_title),
        skipPartiallyExpanded = true,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
        ) {
            KCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1)) {
                    Text(
                        text = ref.filename,
                        style = NativeTypography.mobile.headline,
                        color = palette.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                        Text(
                            text = formatAttachmentSize(ref.sizeBytes, locale),
                            style = NativeTypography.mobile.footnote,
                            color = palette.ink2,
                        )
                        Text(
                            text = ref.contentType.wireValue,
                            style = NativeTypography.mobile.caption,
                            color = palette.ink3,
                        )
                    }
                }
            }

            when (state) {
                is AttachmentPreviewState.Loading -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = KoderaTokens.Space.s6),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(KoderaTokens.Space.s6),
                            color = palette.accentInk,
                        )
                        Text(
                            text = stringResource(R.string.attachment_preview_loading),
                            style = NativeTypography.mobile.footnote,
                            color = palette.ink2,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
                is AttachmentPreviewState.Failed -> {
                    KBanner(
                        message = stringResource(R.string.attachment_preview_error),
                        tone = KBannerTone.Warn,
                        actionLabel = stringResource(R.string.conversation_retry_send),
                        onAction = onRetry,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                is AttachmentPreviewState.Ready -> {
                    val previewBitmap = decodedBitmap
                    if (previewBitmap != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(KoderaTokens.Radius.md))
                                .background(palette.sunken)
                                .padding(KoderaTokens.Space.s2),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                bitmap = previewBitmap.asImageBitmap(),
                                contentDescription = ref.filename,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 320.dp),
                            )
                        }
                    }
                    saveFeedbackRes?.let { res ->
                        KBanner(
                            message = stringResource(res),
                            tone = if (saveIsError) KBannerTone.Warn else KBannerTone.Info,
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    KButton(
                        label = stringResource(R.string.attachment_preview_save),
                        onClick = { createDocumentLauncher.launch(ref.filename) },
                        fullWidth = true,
                    )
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

internal fun decodeBoundedBitmap(bytes: ByteArray, maxEdgePx: Int): Bitmap? {
    if (bytes.isEmpty() || maxEdgePx <= 0) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val width = bounds.outWidth
    val height = bounds.outHeight
    if (width <= 0 || height <= 0) return null
    var sampleSize = 1
    while (width / sampleSize > maxEdgePx || height / sampleSize > maxEdgePx) {
        sampleSize *= 2
    }
    val decodeOpts = BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) }.getOrNull()
}

internal fun formatAttachmentSize(sizeBytes: Int, locale: Locale): String {
    val isFrench = locale.language.equals("fr", ignoreCase = true)
    return when {
        sizeBytes >= 1_000_000 -> String.format(locale, "%.1f %s", sizeBytes / 1_000_000.0, if (isFrench) "Mo" else "MB")
        sizeBytes >= 1_000 -> String.format(locale, "%.1f %s", sizeBytes / 1_000.0, if (isFrench) "Ko" else "KB")
        else -> "$sizeBytes ${if (isFrench) "o" else "B"}"
    }
}
