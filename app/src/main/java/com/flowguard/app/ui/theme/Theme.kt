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
    val ObsidianBg = Color(0xFF07090E)
    val CharcoalSurface = Color(0xFF121620)

    // Vivid Smoked Glass Surfaces
    val SmokedGlassTop = Color(0xCC212736)
    val SmokedGlassMid = Color(0xBF151A25)
    val SmokedGlassBottom = Color(0xD90E121A)
    val GlassBorderBright = Color(0x4DFFFFFF)
    val GlassBorderMid = Color(0x26FFFFFF)
    val GlassBorderDim = Color(0x14FFFFFF)
    val GlassSpecularHighlight = Color(0x38FFFFFF)
    val GlassSheen = Color(0x1CFFFFFF)

    // Official Brand Palette (#26D5BE Teal, #FF7043 / #FF3D00 Amber, #1A237E Cyber Blue)
    val TealAccent = Color(0xFF26D5BE)
    val TealSoft = Color(0xFF66EFE0)
    val TealGlow = Color(0x4226D5BE)

    val AmberAccent = Color(0xFFFF7043)
    val AmberDeep = Color(0xFFFF3D00)
    val AmberSoft = Color(0xFFFF9B7A)
    val AmberGlow = Color(0x45FF7043)

    val CyberBlue = Color(0xFF1A237E)
    val CyberBlueGlow = Color(0x44283593)
    val WarpCyan = Color(0xFF38BDF8)
    val WarpGlow = Color(0x3A38BDF8)

    val DangerRed = Color(0xFFEF5350)
    val TextPrimary = Color(0xFFF5F7FB)
    val TextSecondary = Color(0xFFA3ACC0)
    val TextMuted = Color(0xFF6A748A)
    val TrackDark = Color(0xFF161B26)
}

private val FlowGuardDarkColorScheme = darkColorScheme(
    primary = FlowGuardColors.AmberAccent,
    onPrimary = Color.White,
    secondary = FlowGuardColors.TealAccent,
    onSecondary = Color(0xFF071514),
    tertiary = FlowGuardColors.AmberDeep,
    background = FlowGuardColors.ObsidianBg,
    onBackground = FlowGuardColors.TextPrimary,
    surface = FlowGuardColors.CharcoalSurface,
    onSurface = FlowGuardColors.TextPrimary,
    surfaceVariant = Color(0xFF1A1F2C),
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
