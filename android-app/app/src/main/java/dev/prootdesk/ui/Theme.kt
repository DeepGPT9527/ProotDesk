package dev.prootdesk.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.prootdesk.R

/**
 * ProotDesk design tokens.
 *
 * Neutral graphite surfaces carry the content; one cobalt accent marks what can be acted on.
 * Green, amber and red are reserved for container state and are never used as decoration.
 */
@Immutable
data class DsColors(
    val dark: Boolean,
    val bg: Color, val surface: Color, val raised: Color, val sunken: Color,
    val border: Color, val borderStrong: Color,
    val text: Color, val textSecondary: Color, val textMuted: Color,
    val accent: Color, val accentSolid: Color, val onAccentSolid: Color,
    val ok: Color, val warn: Color, val danger: Color, val idle: Color,
    val scrim: Color,
) {
    /** Tinted fill for a tone, resolved against the card surface so it never shows through. */
    fun soft(tone: Color, on: Color = surface): Color = tone.copy(alpha = if (dark) 0.16f else 0.11f).compositeOver(on)
    fun edge(tone: Color): Color = tone.copy(alpha = if (dark) 0.42f else 0.36f)
}

val DarkDsColors = DsColors(
    dark = true,
    bg = Color(0xFF111315), surface = Color(0xFF191C1F), raised = Color(0xFF21252A), sunken = Color(0xFF0C0E10),
    border = Color(0xFF2A2F35), borderStrong = Color(0xFF414851),
    text = Color(0xFFE9EBED), textSecondary = Color(0xFFA9AFB7), textMuted = Color(0xFF8D949E),
    accent = Color(0xFF8CB0FF), accentSolid = Color(0xFF3A6BE0), onAccentSolid = Color(0xFFFFFFFF),
    ok = Color(0xFF45D48A), warn = Color(0xFFF0B24A), danger = Color(0xFFFF7B70), idle = Color(0xFF8C939C),
    scrim = Color(0xB3000000),
)

val LightDsColors = DsColors(
    dark = false,
    bg = Color(0xFFF1F2F4), surface = Color(0xFFFFFFFF), raised = Color(0xFFFFFFFF), sunken = Color(0xFFE9EBEE),
    border = Color(0xFFDCDFE4), borderStrong = Color(0xFFB9BFC7),
    text = Color(0xFF16181B), textSecondary = Color(0xFF4F565F), textMuted = Color(0xFF5F6670),
    accent = Color(0xFF2350C8), accentSolid = Color(0xFF2350C8), onAccentSolid = Color(0xFFFFFFFF),
    ok = Color(0xFF0C7340), warn = Color(0xFF8A5800), danger = Color(0xFFBF3328), idle = Color(0xFF5F6670),
    scrim = Color(0x8A0E1013),
)

/** The terminal keeps one fixed palette in both themes; it is shared with assets/terminal. */
object TerminalPalette {
    val background = Color(0xFF0C0E10)
    val foreground = Color(0xFFE9EBED)
    val chrome = Color(0xFF191C1F)
}

val LocalDsColors = staticCompositionLocalOf { DarkDsColors }

/** Identifiers a machine also reads (names, references, ports, paths, digests) are set in mono. */
val MonoFamily = FontFamily(
    Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
    Font(R.font.jetbrains_mono_medium, FontWeight.Medium),
    Font(R.font.jetbrains_mono_bold, FontWeight.Bold),
)

object Ds {
    val colors: DsColors @Composable @ReadOnlyComposable get() = LocalDsColors.current

    // Spacing: a 4dp grid. Screen gutters are 16, card padding 14, related rows 8 apart.
    val gutter = 16.dp
    val cardPadding = 14.dp

    val cardShape = RoundedCornerShape(12.dp)
    val controlShape = RoundedCornerShape(9.dp)
    val chipShape = RoundedCornerShape(6.dp)
    val sheetShape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)

    val monoTitle = TextStyle(fontFamily = MonoFamily, fontWeight = FontWeight.Medium, fontSize = 15.5.sp, lineHeight = 21.sp)
    val mono = TextStyle(fontFamily = MonoFamily, fontWeight = FontWeight.Normal, fontSize = 12.5.sp, lineHeight = 18.sp)
    val monoSmall = TextStyle(fontFamily = MonoFamily, fontWeight = FontWeight.Normal, fontSize = 11.sp, lineHeight = 16.sp)
    val monoLabel = TextStyle(fontFamily = MonoFamily, fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 14.sp)
    val brand = TextStyle(fontFamily = MonoFamily, fontWeight = FontWeight.Bold, fontSize = 17.sp, lineHeight = 22.sp, letterSpacing = (-0.2).sp)
}

private val DsTypography = Typography().let { base ->
    base.copy(
        headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp),
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 19.sp, lineHeight = 26.sp),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp, letterSpacing = 0.sp),
        titleSmall = base.titleSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
        bodyLarge = base.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp, letterSpacing = 0.sp),
        bodyMedium = base.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
        bodySmall = base.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp, letterSpacing = 0.sp),
        labelLarge = base.labelLarge.copy(fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
        labelMedium = base.labelMedium.copy(fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp),
        labelSmall = base.labelSmall.copy(fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 15.sp, letterSpacing = 0.sp),
    )
}

private val DsShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp), small = RoundedCornerShape(9.dp), medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp), extraLarge = RoundedCornerShape(18.dp),
)

private fun DsColors.material(): ColorScheme {
    val onPrimary = if (dark) Color(0xFF0A1C45) else Color.White
    val container = soft(accent)
    return if (dark) darkColorScheme(
        primary = accent, onPrimary = onPrimary, primaryContainer = container, onPrimaryContainer = accent,
        secondary = accent, onSecondary = onPrimary, secondaryContainer = container, onSecondaryContainer = accent,
        tertiary = ok, onTertiary = Color(0xFF05301B),
        background = bg, onBackground = text, surface = surface, onSurface = text,
        surfaceVariant = sunken, onSurfaceVariant = textSecondary, surfaceTint = Color.Transparent,
        outline = borderStrong, outlineVariant = border, error = danger, onError = Color(0xFF3B0A06),
        errorContainer = soft(danger), onErrorContainer = danger, scrim = Color.Black,
        surfaceContainerLowest = sunken, surfaceContainerLow = raised, surfaceContainer = raised,
        surfaceContainerHigh = raised, surfaceContainerHighest = Color(0xFF2B3036),
        inverseSurface = text, inverseOnSurface = bg, inversePrimary = accentSolid,
    ) else lightColorScheme(
        primary = accent, onPrimary = onPrimary, primaryContainer = container, onPrimaryContainer = accent,
        secondary = accent, onSecondary = onPrimary, secondaryContainer = container, onSecondaryContainer = accent,
        tertiary = ok, onTertiary = Color.White,
        background = bg, onBackground = text, surface = surface, onSurface = text,
        surfaceVariant = sunken, onSurfaceVariant = textSecondary, surfaceTint = Color.Transparent,
        outline = borderStrong, outlineVariant = border, error = danger, onError = Color.White,
        errorContainer = soft(danger), onErrorContainer = danger, scrim = Color.Black,
        surfaceContainerLowest = Color.White, surfaceContainerLow = raised, surfaceContainer = raised,
        surfaceContainerHigh = raised, surfaceContainerHighest = sunken,
        inverseSurface = text, inverseOnSurface = bg, inversePrimary = Color(0xFF8CB0FF),
    )
}

@Composable
fun DsTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val colors = if (dark) DarkDsColors else LightDsColors
    CompositionLocalProvider(LocalDsColors provides colors) {
        MaterialTheme(colorScheme = colors.material(), typography = DsTypography, shapes = DsShapes, content = content)
    }
}
