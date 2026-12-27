package io.dockerdroid.ai

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val OkGreen = Color(0xFF8CE99A)
val WarnAmber = Color(0xFFFFD43B)
val ErrRed = Color(0xFFFF8A80)
val AccentBlue = Color(0xFF6CB6FF)
val PanelBackground = Color(0xFF111820)
val PanelVariant = Color(0xFF1B2530)
val DimText = Color(0xFF9FB3C8)

private val DockerDroidColors = darkColorScheme(
    primary = AccentBlue,
    onPrimary = Color(0xFF003258),
    primaryContainer = Color(0xFF1B3A57),
    onPrimaryContainer = Color(0xFFD6E9FF),
    secondary = OkGreen,
    onSecondary = Color(0xFF00391A),
    secondaryContainer = Color(0xFF173F29),
    onSecondaryContainer = Color(0xFFC8F5D5),
    tertiary = WarnAmber,
    onTertiary = Color(0xFF3F2E00),
    background = Color(0xFF0B0F14),
    onBackground = Color(0xFFD9E2EC),
    surface = PanelBackground,
    onSurface = Color(0xFFD9E2EC),
    surfaceVariant = PanelVariant,
    onSurfaceVariant = DimText,
    error = ErrRed,
    onError = Color(0xFF3B0000),
    outline = Color(0xFF3A4A5C),
)

@Composable
fun DockerDroidTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DockerDroidColors,
        content = content,
    )
}
