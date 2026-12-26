package com.eternalz.worldmigrator.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily

val Background = Color(0xFF101B18)
val Surface = Color(0xFF172520)
val SurfaceHigh = Color(0xFF20332C)
val Accent = Color(0xFF4ADE80)
val AccentDark = Color(0xFF123B26)
val Text = Color(0xFFF4F8F2)
val Muted = Color(0xFF9DB3A8)
val Blue = Color(0xFF8DD3FF)
val Warning = Color(0xFFFBBF24)
val Error = Color(0xFFFF8A80)

private val colors = darkColorScheme(
    primary = Accent, onPrimary = Background, primaryContainer = AccentDark, onPrimaryContainer = Accent,
    secondary = Blue, onSecondary = Background, secondaryContainer = Color(0xFF173647), onSecondaryContainer = Blue,
    background = Background, onBackground = Text, surface = Surface, onSurface = Text,
    surfaceVariant = SurfaceHigh, onSurfaceVariant = Muted, error = Error, onError = Background,
    outline = Color(0xFF365047), outlineVariant = Color(0xFF294038),
)

@Composable
fun EternalzTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors, typography = Typography(), content = content)
}
