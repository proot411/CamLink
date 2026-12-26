package com.camlink.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/*
 * CamLink is a monitoring tool used next to video gear, so it is dark by
 * design (a light theme would fight the preview surface) and uses a single
 * accent for every active state.
 */
private val CamLinkColorScheme = darkColorScheme(
    primary = Accent,
    onPrimary = OnAccent,
    primaryContainer = AccentDim,
    onPrimaryContainer = Accent,
    secondary = Accent,
    onSecondary = OnAccent,
    background = Background,
    onBackground = TextPrimary,
    surface = Surface,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceAlt,
    onSurfaceVariant = TextMuted,
    surfaceContainer = Surface,
    surfaceContainerHigh = SurfaceAlt,
    outline = Border,
    outlineVariant = Border,
    error = Danger,
    onError = Color.Black,
)

/** Mono style for status readouts (FPS, bitrate, URLs) — the instrument voice. */
val MonoStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 12.sp,
    letterSpacing = 0.4.sp,
)

private val CamLinkTypography = Typography()

@Composable
fun CamLinkTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CamLinkColorScheme,
        typography = CamLinkTypography,
        content = content,
    )
}
