package io.dockerdroid.ai

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val OkGreen = Color(0xFF8CE99A)
val WarnAmber = Color(0xFFFFD43B)
val ErrRed = Color(0xFFFF8A80)
val AccentBlue = Color(0xFF6CB6FF)
val PanelBackground = Color(0xFF10161E)
val PanelVariant = Color(0xFF19222D)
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
    background = Color(0xFF080C11),
    onBackground = Color(0xFFD9E2EC),
    surface = PanelBackground,
    onSurface = Color(0xFFD9E2EC),
    surfaceVariant = PanelVariant,
    onSurfaceVariant = DimText,
    surfaceContainerLowest = Color(0xFF06090D),
    surfaceContainerLow = Color(0xFF0C1219),
    surfaceContainer = PanelBackground,
    surfaceContainerHigh = Color(0xFF15202B),
    surfaceContainerHighest = Color(0xFF1D2A37),
    error = ErrRed,
    onError = Color(0xFF3B0000),
    outline = Color(0xFF3A4A5C),
    outlineVariant = Color(0xFF24313F),
    surfaceTint = AccentBlue,
)

private val DockerDroidTypography = Typography(
    titleLarge = TextStyle(
        fontSize = 21.sp,
        lineHeight = 25.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontSize = 15.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.1.sp,
    ),
    titleSmall = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    bodyLarge = TextStyle(
        fontSize = 13.sp,
        fontWeight = FontWeight.Normal,
    ),
    bodyMedium = TextStyle(
        fontSize = 13.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.Normal,
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 17.sp,
        fontWeight = FontWeight.Normal,
    ),
    labelLarge = TextStyle(
        fontSize = 13.sp,
        lineHeight = 17.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.Medium,
    ),
)

private val DockerDroidShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(11.dp),
    large = RoundedCornerShape(14.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

@Composable
fun DockerDroidTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DockerDroidColors,
        typography = DockerDroidTypography,
        shapes = DockerDroidShapes,
        content = content,
    )
}
