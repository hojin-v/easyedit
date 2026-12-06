package com.collector.videoeditor.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object EditorColors {
    val Black = Color(0xFF000000)
    val SurfaceDark = Color(0xFF111215)
    val CardDark = Color(0xFF1A1C21)
    val CardElevated = Color(0xFF242730)
    val Divider = Color(0xFF2C2F3A)

    val OneUiBlue = Color(0xFF3E91FF)
    val OneUiBlueSoft = Color(0x333E91FF)
    val TrimYellow = Color(0xFFFFD54F)
    val KeepGreen = Color(0xFF00DF9A)
    val DiscardRed = Color(0xFFFF5A5F)
    val TextPrimary = Color(0xFFF5F7FA)
    val TextSecondary = Color(0xFF9AA1B2)
    val TextMuted = Color(0xFF676E7E)
}

private val CollectorDarkScheme = darkColorScheme(
    primary = EditorColors.OneUiBlue,
    onPrimary = Color.White,
    secondary = EditorColors.KeepGreen,
    onSecondary = Color.Black,
    background = EditorColors.Black,
    onBackground = EditorColors.TextPrimary,
    surface = EditorColors.SurfaceDark,
    onSurface = EditorColors.TextPrimary,
    surfaceVariant = EditorColors.CardDark,
    onSurfaceVariant = EditorColors.TextSecondary,
    error = EditorColors.DiscardRed
)

@Composable
fun CollectorTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CollectorDarkScheme,
        content = content
    )
}
