package io.kodera.android.ui.kit

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import io.kodera.tokens.KoderaTokens

internal enum class KIconName {
    Back, Close, ChevronRight, ChevronDown, More, Settings, Search, Info, Refresh,
    Hash, Lock, Speaker, AroundMe, Chat, Person, PersonPlus,
    Add, Send, Reply, React, Copy, Edit, Trash,
    Mic, MicOff, Headphones, PhoneEnd, Check, Warning,
    Video, VideoOff, CameraFlip, Pin;

    internal val imageVector: ImageVector by lazy { buildIconVector(this) }
}

internal enum class KIconSize(val dp: Dp) {
    Sm(KoderaTokens.Mobile.Icon.sm),
    Md(KoderaTokens.Mobile.Icon.md),
    Lg(KoderaTokens.Mobile.Icon.lg),
    Xl(KoderaTokens.Mobile.Icon.xl),
}

@Composable
internal fun KIcon(
    icon: KIconName,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: KIconSize = KIconSize.Md,
    tint: Color = LocalContentColor.current,
) {
    Icon(
        imageVector = icon.imageVector,
        contentDescription = contentDescription,
        modifier = modifier.size(size.dp),
        tint = tint,
    )
}

internal fun Modifier.kHitTarget(): Modifier = sizeIn(
    minWidth = KoderaTokens.Mobile.HitTarget.minimum,
    minHeight = KoderaTokens.Mobile.HitTarget.minimum,
)

private fun buildIconVector(icon: KIconName): ImageVector = ImageVector.Builder(
    name = icon.name,
    defaultWidth = KIconSize.Lg.dp,
    defaultHeight = KIconSize.Lg.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
    autoMirror = when (icon) {
        KIconName.Back, KIconName.ChevronRight, KIconName.Reply -> true
        else -> false
    },
).addPath(
    pathData = PathParser().parsePathString(icon.outline).toNodes(),
    stroke = SolidColor(Color.White),
    strokeLineWidth = 1.75f,
    strokeLineCap = StrokeCap.Round,
    strokeLineJoin = StrokeJoin.Round,
).build()

private val KIconName.outline: String
    get() = when (this) {
        KIconName.Back -> "M19 12H5 M11 6L5 12l6 6"
        KIconName.Close -> "M6 6l12 12 M18 6L6 18"
        KIconName.ChevronRight -> "M9 5l7 7-7 7"
        KIconName.ChevronDown -> "M5 9l7 7 7-7"
        KIconName.More -> "M5 12h0.5 M11.75 12h0.5 M18.5 12h0.5"
        KIconName.Settings ->
            "M10 3h4l0.8 2.8 2 1.2 2.8-0.7 2 3.4-2 2.1v0.4l2 2.1-2 3.4-2.8-0.7-2 1.2L14 21h-4" +
                "l-0.8-2.8-2-1.2-2.8 0.7-2-3.4 2-2.1v-0.4l-2-2.1 2-3.4 2.8 0.7 2-1.2Z " +
                "M15 12a3 3 0 1 1-6 0 3 3 0 1 1 6 0Z"
        KIconName.Search -> "M16.5 10a6.5 6.5 0 1 1-13 0 6.5 6.5 0 1 1 13 0Z M15 15l5.5 5.5"
        KIconName.Info -> "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0Z M12 11v5 M12 8h0.1"
        KIconName.Refresh -> "M20 5v5h-5 M20 10a8.2 8.2 0 0 0-14-4 M4 19v-5h5 M4 14a8.2 8.2 0 0 0 14 4"
        KIconName.Hash -> "M10 4L7 20 M17 4l-3 16 M4 9h16 M3 15h16"
        KIconName.Lock -> "M7.5 10V7a4.5 4.5 0 0 1 9 0v3 M7 10h10q2 0 2 2v7q0 2-2 2H7q-2 0-2-2v-7q0-2 2-2Z M12 14v3"
        KIconName.Speaker -> "M4 9h4l5-4v14l-5-4H4Z M16 9a4 4 0 0 1 0 6 M18.5 6.5a7.5 7.5 0 0 1 0 11"
        KIconName.AroundMe ->
            "M19 12a7 7 0 1 1-14 0 7 7 0 1 1 14 0Z M12 3v2 M12 19v2 M3 12h2 M19 12h2 " +
                "M14 12a2 2 0 1 1-4 0 2 2 0 1 1 4 0Z"
        KIconName.Chat -> "M7 4h10q4 0 4 4v5q0 4-4 4h-6l-5 3v-3q-3-0.5-3-4V8q0-4 4-4Z M7 9h10 M7 12.5h6"
        KIconName.Person -> "M16 8a4 4 0 1 1-8 0 4 4 0 1 1 8 0Z M4 20v-1a5 5 0 0 1 5-5h6a5 5 0 0 1 5 5v1"
        KIconName.PersonPlus -> "M13 8a3.5 3.5 0 1 1-7 0 3.5 3.5 0 1 1 7 0Z M3 20v-1a5 5 0 0 1 5-5h3a5 5 0 0 1 5 5v1 M18.5 7v7 M15 10.5h7"
        KIconName.Add -> "M12 5v14 M5 12h14"
        KIconName.Send -> "M3 9l18-6-6 18-3.5-8.5Z M11.5 12.5L21 3"
        KIconName.Reply -> "M10 5l-6 6 6 6 M4 11h10a6 6 0 0 1 6 6v2"
        KIconName.React -> "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0Z M8 10h0.25 M15.75 10H16 M8 14q4 5 8 0"
        KIconName.Copy -> "M15 3H5q-2 0-2 2v10 M10 7h9q2 0 2 2v10q0 2-2 2h-9q-2 0-2-2V9q0-2 2-2Z"
        KIconName.Edit -> "M4 15.5 15.5 4q1.5-1.5 3 0L20 5.5q1.5 1.5 0 3L8.5 20 3 21Z M13.5 6l4.5 4.5"
        KIconName.Trash -> "M3.5 6.5h17 M9 6.5V4h6v2.5 M6 6.5l1 12.5q0.2 2 2 2h6q1.8 0 2-2l1-12.5 M10 10v7 M14 10v7"
        KIconName.Mic -> "M9 6a3 3 0 0 1 6 0v6a3 3 0 0 1-6 0Z M5 11v1a7 7 0 0 0 14 0v-1 M12 19v3 M9 22h6"
        KIconName.MicOff ->
            "M9 6a3 3 0 0 1 6 0v4 M9 12v0.5a3 3 0 0 0 3 2.5 M5 11v1a7 7 0 0 0 11.5 5.4 M19 11v1q0 1.1-0.3 2 " +
                "M12 19v3 M9 22h6 M3 3l18 18"
        KIconName.Headphones -> "M4 17v-5a8 8 0 0 1 16 0v5 M4 14h2q2 0 2 2v3q0 1-1 1H6q-2 0-2-2Z M20 14h-2q-2 0-2 2v3q0 1 1 1h1q2 0 2-2Z"
        KIconName.PhoneEnd ->
            "M3 12q9-8 18 0l0.5 3q0.2 1-1 1h-3q-1 0-1.3-1l-0.7-2q-3.5-1.5-7 0l-0.7 2q-0.3 1-1.3 1h-3q-1.2 0-1-1Z"
        KIconName.Check -> "M4.5 12l5 5 10-10"
        KIconName.Warning -> "M10.5 4.5q1.5-2.5 3 0L21 17q1.5 3-1.5 3h-15Q1.5 20 3 17Z M12 9v4 M12 16.5h0.1"
        KIconName.Video -> "M3.5 7.5q0-2 2-2h8q2 0 2 2v9q0 2-2 2h-8q-2 0-2-2Z M15.5 10l5-3v10l-5-3"
        KIconName.VideoOff ->
            "M3.5 8.5v8q0 2 2 2h8q1.2 0 1.8-0.8 M15.5 11.5v-4q0-2-2-2h-5 M15.5 10l5-3v10l-3.5-2.1 M3 3l18 18"
        KIconName.CameraFlip ->
            "M4 8.5q0-2 2-2h2l1.2-1.8h5.6L16 6.5h2q2 0 2 2v9q0 2-2 2H6q-2 0-2-2Z " +
                "M9.5 12.5a3 3 0 0 1 5-1.5 M14.5 13.5a3 3 0 0 1-5 1.5"
        KIconName.Pin -> "M9 4h6l-1 5 3 3v1.5H7V12l3-3Z M12 13.5V21"
    }
