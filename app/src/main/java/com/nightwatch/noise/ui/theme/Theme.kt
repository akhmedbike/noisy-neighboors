package com.nightwatch.noise.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Акцент — янтарный: достаточно яркий на чёрном и не бьёт по глазам ночью, как синий или белый. */
val Accent = Color(0xFFFFB300)
val Alert = Color(0xFFFF5252)
val Ok = Color(0xFF69F0AE)
val RecordingDot = Color(0xFFFF3B30)

/**
 * AMOLED-чёрная палитра (#000000): на органических дисплеях чёрные пиксели полностью выключены,
 * так что экран не светится ночью и меньше выгорает при круглосуточной работе.
 */
private val NightWatchColors = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF1C1300),
    primaryContainer = Color(0xFF3B2A00),
    onPrimaryContainer = Color(0xFFFFDF9E),
    secondary = Color(0xFF9CD6FF),
    onSecondary = Color(0xFF00344F),
    secondaryContainer = Color(0xFF1B4A66),
    onSecondaryContainer = Color(0xFFCDE5FF),
    tertiary = Color(0xFFFF8A80),
    error = Alert,
    onError = Color(0xFF370001),
    background = Color.Black,
    onBackground = Color(0xFFE8E8E8),
    surface = Color.Black,
    onSurface = Color(0xFFE8E8E8),
    surfaceVariant = Color(0xFF121212),
    onSurfaceVariant = Color(0xFFB3B3B3),
    surfaceContainer = Color(0xFF111111),
    surfaceContainerHigh = Color(0xFF1B1B1B),
    surfaceContainerHighest = Color(0xFF242424),
    outline = Color(0xFF6A6A6A),
    outlineVariant = Color(0xFF2A2A2A),
)

@Composable
fun NightWatchTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NightWatchColors,
        content = content,
    )
}
