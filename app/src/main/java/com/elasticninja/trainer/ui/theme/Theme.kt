package com.elasticninja.trainer.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import android.graphics.Typeface
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Light palette from the designer handover: snow background, white-ish cards, ink text. */
object TrainerColors {
    val Background = Color(0xFFE6EEF4)
    val Surface = Color(0xFFFBFDFE)
    val SurfaceHigh = Color(0xFFD3E0EA)
    val Accent = Color(0xFFD8430F)
    val Rest = Color(0xFF1C5BB8)
    val Text = Color(0xFF13283A)
    val TextMuted = Color(0xFF48606F)
    val Done = Color(0xFF187A43)
    val Track = Color(0xFFD3E0EA)
    /** Accent darkened to the week-4 orange so white labels on it reach 4.5:1. */
    val AccentFill get() = Week4
    val OnAccent = Color.White
    val Week1 = Color(0xFF187A43)
    val Week2 = Color(0xFF1C5BB8)
    val Week3 = Color(0xFF15191D)
    val Week4 = Color(0xFFC23C0D)
    val Outline = Color(0xFF5F7888)
    /** Trail map scenery (designer page). */
    val MapIce = Color(0xFFC3D5E2)
    val MapSnow = Color(0xFFFBFDFE)
    val MapShade = Color(0xFFE3EDF4)
    val MapPine = Color(0xFF2D5A4A)
}

private val Scheme = lightColorScheme(
    primary = TrainerColors.AccentFill,
    onPrimary = TrainerColors.OnAccent,
    primaryContainer = TrainerColors.AccentFill,
    onPrimaryContainer = TrainerColors.OnAccent,
    secondary = TrainerColors.Text,
    onSecondary = Color.White,
    secondaryContainer = TrainerColors.SurfaceHigh,
    onSecondaryContainer = TrainerColors.Text,
    tertiary = TrainerColors.Done,
    onTertiary = Color.White,
    tertiaryContainer = TrainerColors.SurfaceHigh,
    onTertiaryContainer = TrainerColors.Text,
    error = Color(0xFFA3271B),
    onError = Color.White,
    errorContainer = Color(0xFFF9DEDA),
    onErrorContainer = Color(0xFF410E0B),
    surfaceTint = Color.Transparent,
    inverseSurface = TrainerColors.Text,
    inverseOnSurface = TrainerColors.Background,
    inversePrimary = Color(0xFFFFB59A),
    outlineVariant = TrainerColors.Track,
    background = TrainerColors.Background,
    onBackground = TrainerColors.Text,
    surface = TrainerColors.Surface,
    onSurface = TrainerColors.Text,
    surfaceVariant = TrainerColors.SurfaceHigh,
    onSurfaceVariant = TrainerColors.TextMuted,
    surfaceContainerLowest = TrainerColors.Surface,
    surfaceContainerLow = TrainerColors.Surface,
    surfaceContainer = TrainerColors.Surface,
    surfaceContainerHigh = TrainerColors.Surface,
    surfaceContainerHighest = TrainerColors.Surface,
    outline = TrainerColors.Outline,
)

/** Tabular figures so counters and clocks do not jitter as digits change. */
const val TABULAR = "tnum"

object TrainerType {
    val Huge = TextStyle(fontSize = 120.sp, lineHeight = 124.sp, fontFamily = CondensedFamily, fontWeight = FontWeight.Bold, fontFeatureSettings = TABULAR)
    val Big = TextStyle(fontSize = 64.sp, lineHeight = 68.sp, fontFamily = CondensedFamily, fontWeight = FontWeight.Bold, fontFeatureSettings = TABULAR)
    val Clock = TextStyle(fontSize = 36.sp, lineHeight = 40.sp, fontFamily = CondensedFamily, fontWeight = FontWeight.Bold, fontFeatureSettings = TABULAR)
    val Stat = TextStyle(fontSize = 28.sp, lineHeight = 32.sp, fontFamily = CondensedFamily, fontWeight = FontWeight.Bold, fontFeatureSettings = TABULAR)
}

/** Platform condensed sans (no bundled or downloaded font); falls back to the default sans. */
val CondensedFamily = FontFamily(Typeface.create("sans-serif-condensed", Typeface.BOLD))

private val Base = Typography()
private val AppTypography = Typography(
    headlineLarge = Base.headlineLarge.copy(fontFamily = CondensedFamily, fontWeight = FontWeight.ExtraBold),
    headlineMedium = Base.headlineMedium.copy(fontFamily = CondensedFamily, fontWeight = FontWeight.Bold),
    headlineSmall = Base.headlineSmall.copy(fontFamily = CondensedFamily, fontWeight = FontWeight.Bold),
    titleLarge = Base.titleLarge.copy(fontFamily = CondensedFamily, fontWeight = FontWeight.Bold),
    titleMedium = Base.titleMedium.copy(fontFamily = CondensedFamily, fontWeight = FontWeight.Bold),
    bodyLarge = Base.bodyLarge.copy(fontSize = 18.sp, lineHeight = 26.sp),
    labelLarge = Base.labelLarge.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
)

@Composable
fun TrainerTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Scheme, typography = AppTypography, content = content)
}
