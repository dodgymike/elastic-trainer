package com.elasticninja.trainer.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Alpine night palette: high contrast for glancing at the phone mid-workout. */
object TrainerColors {
    val Background = Color(0xFF0E1A24)
    val Surface = Color(0xFF172634)
    val SurfaceHigh = Color(0xFF213547)
    val Accent = Color(0xFFFF6B35)
    val Ice = Color(0xFF7FD1FF)
    val Text = Color(0xFFF4F1EA)
    val TextMuted = Color(0xFFB9C3CC)
    val Success = Color(0xFF7BD88F)
    val Track = Color(0xFF2C4256)
}

private val Scheme = darkColorScheme(
    primary = TrainerColors.Accent,
    onPrimary = Color(0xFF1A0A02),
    primaryContainer = TrainerColors.Accent,
    onPrimaryContainer = Color(0xFF1A0A02),
    secondary = TrainerColors.Ice,
    onSecondary = Color(0xFF00131F),
    secondaryContainer = TrainerColors.SurfaceHigh,
    onSecondaryContainer = TrainerColors.Text,
    tertiary = TrainerColors.Success,
    onTertiary = Color(0xFF00210B),
    tertiaryContainer = TrainerColors.SurfaceHigh,
    onTertiaryContainer = TrainerColors.Text,
    surfaceTint = TrainerColors.Accent,
    inverseSurface = TrainerColors.Text,
    inverseOnSurface = TrainerColors.Background,
    inversePrimary = TrainerColors.Accent,
    outlineVariant = TrainerColors.Track,
    background = TrainerColors.Background,
    onBackground = TrainerColors.Text,
    surface = TrainerColors.Surface,
    onSurface = TrainerColors.Text,
    surfaceVariant = TrainerColors.SurfaceHigh,
    onSurfaceVariant = TrainerColors.TextMuted,
    surfaceContainer = TrainerColors.Surface,
    surfaceContainerHigh = TrainerColors.SurfaceHigh,
    surfaceContainerHighest = TrainerColors.SurfaceHigh,
    outline = TrainerColors.Track,
)

/** Tabular figures so counters and clocks do not jitter as digits change. */
const val TABULAR = "tnum"

object TrainerType {
    val Huge = TextStyle(fontSize = 120.sp, lineHeight = 124.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = TABULAR)
    val Big = TextStyle(fontSize = 64.sp, lineHeight = 68.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = TABULAR)
    val Clock = TextStyle(fontSize = 36.sp, lineHeight = 40.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = TABULAR)
    val Stat = TextStyle(fontSize = 28.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = TABULAR)
}

private val Base = Typography()
private val AppTypography = Typography(
    headlineLarge = Base.headlineLarge.copy(fontWeight = FontWeight.Bold),
    headlineMedium = Base.headlineMedium.copy(fontWeight = FontWeight.Bold),
    titleLarge = Base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    bodyLarge = Base.bodyLarge.copy(fontSize = 18.sp, lineHeight = 26.sp),
    labelLarge = Base.labelLarge.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
)

@Composable
fun TrainerTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Scheme, typography = AppTypography, content = content)
}
