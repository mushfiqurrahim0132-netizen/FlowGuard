package com.flowguard.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object FlowGuardColors {
    val ObsidianBg = Color(0xFF0A0B0E)
    val CharcoalSurface = Color(0xFF13161C)
    val SmokedGlassTop = Color(0xCC1B1F27)
    val SmokedGlassBottom = Color(0xD9101218)
    val GlassBorderBright = Color(0x36FFFFFF)
    val GlassBorderDim = Color(0x14FFFFFF)

    val AmberAccent = Color(0xFFFF6324)
    val AmberSoft = Color(0xFFFF8A4C)
    val AmberGlow = Color(0x38FF6324)

    val TealAccent = Color(0xFF3CB4AC)
    val TealSoft = Color(0xFF66CFC8)
    val TealGlow = Color(0x303CB4AC)

    val DangerRed = Color(0xFFE8534A)
    val TextPrimary = Color(0xFFF3F5F8)
    val TextSecondary = Color(0xFF9AA2B1)
    val TextMuted = Color(0xFF646C7C)
    val TrackDark = Color(0xFF1E222B)
}

private val FlowGuardDarkColorScheme = darkColorScheme(
    primary = FlowGuardColors.AmberAccent,
    onPrimary = Color.White,
    secondary = FlowGuardColors.TealAccent,
    onSecondary = Color(0xFF071514),
    tertiary = FlowGuardColors.AmberSoft,
    background = FlowGuardColors.ObsidianBg,
    onBackground = FlowGuardColors.TextPrimary,
    surface = FlowGuardColors.CharcoalSurface,
    onSurface = FlowGuardColors.TextPrimary,
    surfaceVariant = Color(0xFF1A1E26),
    onSurfaceVariant = FlowGuardColors.TextSecondary,
    error = FlowGuardColors.DangerRed,
    outline = FlowGuardColors.GlassBorderBright
)

private val FlowGuardTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.5).sp,
        color = FlowGuardColors.TextPrimary
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
        color = FlowGuardColors.TextPrimary
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        color = FlowGuardColors.TextPrimary
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = FlowGuardColors.TextSecondary
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.4.sp,
        color = FlowGuardColors.TextSecondary
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.6.sp,
        color = FlowGuardColors.TextMuted
    )
)

@Composable
fun FlowGuardTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = FlowGuardDarkColorScheme,
        typography = FlowGuardTypography,
        content = content
    )
}
