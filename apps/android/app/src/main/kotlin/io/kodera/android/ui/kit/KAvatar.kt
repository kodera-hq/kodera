package io.kodera.android.ui.kit

import android.icu.text.BreakIterator
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens
import java.util.Locale

internal enum class KAvatarSize(val dp: Dp) {
    Xs(KoderaTokens.Mobile.Avatar.xs),
    Sm(KoderaTokens.Mobile.Avatar.sm),
    Md(KoderaTokens.Mobile.Avatar.md),
    Lg(KoderaTokens.Mobile.Avatar.lg),
    Xl(KoderaTokens.Mobile.Avatar.xl),
}

internal enum class KAvatarVariant { Member, Admin, Pending }

internal enum class KMemberTone {
    T1, T2, T3, T4, T5, T6;

    fun containerColor(palette: KoderaTokens.Palette): Color = when (this) {
        T1 -> palette.t1Bg
        T2 -> palette.t2Bg
        T3 -> palette.t3Bg
        T4 -> palette.t4Bg
        T5 -> palette.t5Bg
        T6 -> palette.t6Bg
    }

    fun contentColor(palette: KoderaTokens.Palette): Color = when (this) {
        T1 -> palette.t1Fg
        T2 -> palette.t2Fg
        T3 -> palette.t3Fg
        T4 -> palette.t4Fg
        T5 -> palette.t5Fg
        T6 -> palette.t6Fg
    }
}

internal fun kMemberTone(identity: String): KMemberTone {
    var hash = 0u
    val cpStream = identity.codePoints().iterator()
    while (cpStream.hasNext()) {
        hash = hash * 31u + cpStream.nextInt().toUInt()
    }
    return KMemberTone.entries[(hash % KMemberTone.entries.size.toUInt()).toInt()]
}

// Spell out Unicode whitespace because Android's ICU engine rejects the JVM's (?U) flag.
private val nameWhitespace = Regex("[\\p{Z}\\s\\u0085]+")

internal fun kInitialsOf(name: String): String {
    val words = name.trim().split(nameWhitespace).filter { it.isNotEmpty() }
    if (words.isEmpty()) return ""

    val graphemes = BreakIterator.getCharacterInstance(Locale.ROOT)
    fun initial(word: String): String {
        graphemes.setText(word)
        return word.substring(0, graphemes.next())
    }

    val first = initial(words.first())
    val last = if (words.size > 1) initial(words.last()) else ""
    return (first + last).uppercase(Locale.ROOT)
}

@Composable
internal fun KAvatar(
    name: String,
    modifier: Modifier = Modifier,
    identity: String? = null,
    size: KAvatarSize = KAvatarSize.Md,
    variant: KAvatarVariant = KAvatarVariant.Member,
    anonymous: Boolean = false,
    contentDescription: String? = null,
    decorative: Boolean = false,
) {
    val palette = LocalKoderaPalette.current
    val initials = remember(name) { kInitialsOf(name) }
    val effectiveDescription = if (!decorative) {
        contentDescription?.takeIf { it.isNotBlank() }
            ?: if (anonymous) null else name.trim().takeIf { it.isNotEmpty() }
    } else {
        null
    }
    val (container, content) = when {
        anonymous -> palette.muted to palette.ink3
        variant == KAvatarVariant.Pending -> palette.surface to palette.ink3
        variant == KAvatarVariant.Admin -> palette.inverse to palette.onInverse
        identity != null -> {
            val tone = remember(identity) { kMemberTone(identity) }
            tone.containerColor(palette) to tone.contentColor(palette)
        }
        else -> palette.accentSoft to palette.accentInk
    }
    val outline = if (variant == KAvatarVariant.Pending && !anonymous) {
        Modifier.drawWithCache {
            val width = maxOf(1f, KoderaTokens.Mobile.Border.hairline.toPx())
            val dash = KoderaTokens.Space.s1.toPx()
            val stroke = Stroke(width = width, pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash / 2f)))
            onDrawWithContent {
                drawContent()
                val radius = (this.size.minDimension - width) / 2f
                if (radius > 0f) drawCircle(palette.borderStrong, radius = radius, style = stroke)
            }
        }
    } else {
        Modifier
    }

    Box(
        modifier = modifier.size(size.dp)
            .clip(CircleShape)
            .background(container)
            .then(outline)
            .clearAndSetSemantics {
                effectiveDescription?.let { this.contentDescription = it }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (anonymous || initials.isEmpty()) {
            val iconSize = when (size) {
                KAvatarSize.Xs, KAvatarSize.Sm -> KIconSize.Sm
                KAvatarSize.Md, KAvatarSize.Lg -> KIconSize.Md
                KAvatarSize.Xl -> KIconSize.Xl
            }
            KIcon(KIconName.Person, contentDescription = null, size = iconSize, tint = content)
        } else {
            val typography = NativeTypography.mobile
            val style = when (size) {
                KAvatarSize.Xs -> typography.caption.copy(fontSize = typography.caption.fontSize * 0.75f)
                KAvatarSize.Sm -> typography.caption
                KAvatarSize.Md -> typography.footnote
                KAvatarSize.Lg -> typography.callout
                KAvatarSize.Xl -> typography.title
            }
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1f)) {
                Text(
                    text = initials,
                    color = content,
                    fontWeight = KoderaTokens.FontWeight.semibold,
                    style = style,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

internal enum class KPresenceStatus { Online, Idle, DoNotDisturb, Offline }

internal enum class KPresenceDotSize(val dp: Dp) {
    Sm(KoderaTokens.Mobile.Presence.dotSm),
    Lg(KoderaTokens.Mobile.Presence.dotLg),
}

@Composable
internal fun KPresenceDot(
    status: KPresenceStatus,
    ringColor: Color,
    modifier: Modifier = Modifier,
    size: KPresenceDotSize = KPresenceDotSize.Sm,
    contentDescription: String? = null,
) {
    val palette = LocalKoderaPalette.current
    val ring = KoderaTokens.Mobile.Presence.ringWidth
    val fill = when (status) {
        KPresenceStatus.Online -> palette.ok
        KPresenceStatus.Idle -> palette.warn
        KPresenceStatus.DoNotDisturb -> palette.bad
        KPresenceStatus.Offline -> palette.ink4
    }

    Box(
        modifier = modifier.size(size.dp + ring * 2)
            .drawBehind {
                val ringWidth = ring.toPx()
                val outerRadius = this.size.minDimension / 2f
                val fillRadius = (outerRadius - ringWidth).coerceAtLeast(0f)
                drawCircle(ringColor, radius = outerRadius)
                if (fillRadius > 0f) {
                    drawCircle(fill, radius = fillRadius)
                    when (status) {
                        KPresenceStatus.Offline -> {
                            val cutoutRadius = fillRadius - ringWidth
                            if (cutoutRadius > 0f) drawCircle(ringColor, radius = cutoutRadius)
                        }
                        KPresenceStatus.DoNotDisturb -> {
                            val halfBar = Offset(fillRadius / 2f, 0f)
                            drawLine(
                                color = palette.onInverse,
                                start = center - halfBar,
                                end = center + halfBar,
                                strokeWidth = minOf(ringWidth / 2f, fillRadius),
                            )
                        }
                        else -> Unit
                    }
                }
            }
            .clearAndSetSemantics {
                if (contentDescription != null) this.contentDescription = contentDescription
            },
    )
}
