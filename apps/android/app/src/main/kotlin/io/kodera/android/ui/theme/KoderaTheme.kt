package io.kodera.android.ui.theme

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.kodera.android.settings.UiPreferencesStore
import io.kodera.tokens.KoderaTokens

internal val LocalKoderaPalette = staticCompositionLocalOf { KoderaTokens.dark }
internal val LocalKoderaMaterials = staticCompositionLocalOf { KoderaTokens.MaterialSet.dark }
internal val LocalKoderaTheme = staticCompositionLocalOf { KoderaTokens.Theme.Dark }
internal val LocalKoderaElevation = staticCompositionLocalOf { KoderaTokens.Theme.Dark.elevation }
internal val LocalKoderaReduceMotion = staticCompositionLocalOf { false }
internal val LocalUiPreferences = staticCompositionLocalOf<UiPreferencesStore?> { null }

private val KoderaShapes = Shapes(
    extraSmall = RoundedCornerShape(KoderaTokens.Radius.sm),
    small = RoundedCornerShape(KoderaTokens.Radius.sm),
    medium = RoundedCornerShape(KoderaTokens.Radius.md),
    large = RoundedCornerShape(KoderaTokens.Radius.lg),
    extraLarge = RoundedCornerShape(KoderaTokens.Radius.xl),
)

@Immutable
internal data class KoderaElevation(
    val raised: List<KoderaTokens.ShadowLayer>,
    val overlay: List<KoderaTokens.ShadowLayer>,
    val drawer: List<KoderaTokens.ShadowLayer>,
    val dialog: List<KoderaTokens.ShadowLayer>,
)

private val LightElevation = with(KoderaTokens.ElevationSet.light) {
    KoderaElevation(raised, overlay, drawer, dialog)
}
private val DarkElevation = with(KoderaTokens.ElevationSet.dark) {
    KoderaElevation(raised, overlay, drawer, dialog)
}
private val BlackElevation = with(KoderaTokens.ElevationSet.black) {
    KoderaElevation(raised, overlay, drawer, dialog)
}
private val CielElevation = with(KoderaTokens.ElevationSet.ciel) {
    KoderaElevation(raised, overlay, drawer, dialog)
}
private val CielNuitElevation = with(KoderaTokens.ElevationSet.cielNuit) {
    KoderaElevation(raised, overlay, drawer, dialog)
}

internal val KoderaTokens.Theme.elevation: KoderaElevation
    get() = when (this) {
        KoderaTokens.Theme.Light -> LightElevation
        KoderaTokens.Theme.Dark -> DarkElevation
        KoderaTokens.Theme.Black -> BlackElevation
        KoderaTokens.Theme.Ciel -> CielElevation
        KoderaTokens.Theme.CielNuit -> CielNuitElevation
    }

internal val KoderaTokens.ShadowLayer.nativeElevation: Dp
    get() = (blur + spread).coerceAtLeast(2.dp)

/** The app root's default theme when no preference has been set. */
internal val RootTheme: KoderaTokens.Theme = KoderaTokens.Theme.Dark

internal fun resolveActiveTheme(darkTheme: Boolean): KoderaTokens.Theme =
    if (darkTheme) KoderaTokens.Theme.Dark else KoderaTokens.Theme.Light

internal fun resolveCielTheme(darkTheme: Boolean): KoderaTokens.Theme =
    if (darkTheme) KoderaTokens.Theme.CielNuit else KoderaTokens.Theme.Ciel

internal object KoderaMotion {
    val fast = KoderaTokens.Duration.fast
    val base = KoderaTokens.Duration.base
    val slow = KoderaTokens.Duration.slow
    val out = KoderaTokens.Easing.out
    val curtain = KoderaTokens.Easing.curtain

    fun shouldAnimate(animatorDurationScale: Float): Boolean = animatorDurationScale > 0.0f

    fun <T> snappySpring(): SpringSpec<T> = spring(
        dampingRatio = KoderaTokens.Motion.snappy.dampingRatio,
        stiffness = KoderaTokens.Motion.snappy.stiffness,
    )

    fun <T> gentleSpring(): SpringSpec<T> = spring(
        dampingRatio = KoderaTokens.Motion.gentle.dampingRatio,
        stiffness = KoderaTokens.Motion.gentle.stiffness,
    )
}

private fun readReduceMotion(resolver: ContentResolver): Boolean {
    val scale = runCatching {
        Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }.getOrDefault(1f)
    return !KoderaMotion.shouldAnimate(scale)
}

@Composable
fun KoderaTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    themeOverride: KoderaTokens.Theme? = null,
    content: @Composable () -> Unit,
) {
    val activeTheme = themeOverride ?: resolveActiveTheme(darkTheme)
    val palette = activeTheme.palette
    val materials = activeTheme.materials
    val context = LocalContext.current
    var reduceMotion by remember(context) { mutableStateOf(readReduceMotion(context.contentResolver)) }
    DisposableEffect(context) {
        val resolver = context.contentResolver
        val key = Settings.Global.ANIMATOR_DURATION_SCALE
        fun update() {
            reduceMotion = readReduceMotion(resolver)
        }
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = update()
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(key), false, observer)
        update()
        onDispose { resolver.unregisterContentObserver(observer) }
    }

    val colors = remember(activeTheme) {
        val base = if (activeTheme.isDark) darkColorScheme() else lightColorScheme()
        base.copy(
            primary = palette.action,
            onPrimary = palette.onInverse,
            primaryContainer = palette.accentSoft,
            onPrimaryContainer = palette.accentInk,
            inversePrimary = palette.action,
            secondary = palette.ink2,
            onSecondary = palette.surface,
            secondaryContainer = palette.muted,
            onSecondaryContainer = palette.ink,
            tertiary = palette.ink3,
            onTertiary = palette.surface,
            tertiaryContainer = palette.sunken,
            onTertiaryContainer = palette.ink,
            background = palette.page,
            onBackground = palette.ink,
            surface = palette.surface,
            onSurface = palette.ink,
            surfaceVariant = palette.sunken,
            onSurfaceVariant = palette.ink2,
            surfaceTint = palette.action,
            inverseSurface = palette.inverse,
            inverseOnSurface = palette.onInverse,
            error = palette.bad,
            onError = palette.onInverse,
            errorContainer = palette.badSoft,
            onErrorContainer = palette.badInk,
            outline = palette.borderInput,
            outlineVariant = palette.borderSoft,
            scrim = palette.scrim,
            surfaceBright = palette.surface,
            surfaceDim = palette.sunken,
            surfaceContainerLowest = palette.page,
            surfaceContainerLow = palette.surface,
            surfaceContainer = palette.surface,
            surfaceContainerHigh = palette.elevated,
            surfaceContainerHighest = palette.muted,
        )
    }
    CompositionLocalProvider(
        LocalKoderaPalette provides palette,
        LocalKoderaMaterials provides materials,
        LocalKoderaTheme provides activeTheme,
        LocalKoderaElevation provides activeTheme.elevation,
        LocalKoderaReduceMotion provides reduceMotion,
    ) {
        MaterialTheme(
            colorScheme = colors,
            typography = NativeTypography.material,
            shapes = KoderaShapes,
            content = content,
        )
    }
}

/**
 * Cobalt × Kodera translucent glass card consuming generated `KoderaTokens` panel material,
 * hairline border, and legibility in both `light` (Light Givre) and `dark` (Dark Precision) modes.
 */
@Composable
internal fun CielGlassCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val materials = LocalKoderaMaterials.current
    val frostColor = materials.panel.tint.copy(alpha = materials.panel.alpha)
    Surface(
        modifier = modifier,
        color = frostColor,
        contentColor = palette.ink,
        shape = RoundedCornerShape(KoderaTokens.Radius.lg),
        border = BorderStroke(Dp.Hairline, palette.borderSoft),
        content = content,
    )
}

/** Compact pill badge consuming generated `KoderaTokens` tag/accent surfaces and hairline borders. */
@Composable
internal fun CielBadgePill(
    label: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    textStyle: TextStyle = NativeTypography.caption,
) {
    val palette = LocalKoderaPalette.current
    Surface(
        modifier = modifier,
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(KoderaTokens.Radius.full),
        border = BorderStroke(Dp.Hairline, palette.borderSoft),
    ) {
        Box(
            modifier = Modifier.padding(
                horizontal = KoderaTokens.Space.s2,
                vertical = KoderaTokens.Space.s1,
            ),
        ) {
            Text(text = label, style = textStyle, color = contentColor)
        }
    }
}
