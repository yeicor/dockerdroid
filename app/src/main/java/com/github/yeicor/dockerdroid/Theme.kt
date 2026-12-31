package com.github.yeicor.dockerdroid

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
val WarnAmber = Color(0xFFFFD866)
val ErrRed = Color(0xFFFF8E85)
val AccentBlue = Color(0xFF7CC4FF)
val PanelBackground = Color(0xFF121A22)
val PanelVariant = Color(0xFF1A2530)
val DimText = Color(0xFFA5B4C4)

private val DockerDroidColors = darkColorScheme(
    primary = AccentBlue,
    onPrimary = Color(0xFF003258),
    primaryContainer = Color(0xFF1B3F5F),
    onPrimaryContainer = Color(0xFFD6EAFF),
    secondary = OkGreen,
    onSecondary = Color(0xFF00391A),
    secondaryContainer = Color(0xFF18432B),
    onSecondaryContainer = Color(0xFFC9F7D7),
    tertiary = WarnAmber,
    onTertiary = Color(0xFF3F2E00),
    background = Color(0xFF0A0F14),
    onBackground = Color(0xFFE6EDF5),
    surface = PanelBackground,
    onSurface = Color(0xFFE6EDF5),
    surfaceVariant = PanelVariant,
    onSurfaceVariant = DimText,
    surfaceContainerLowest = Color(0xFF070B0F),
    surfaceContainerLow = Color(0xFF0E151C),
    surfaceContainer = PanelBackground,
    surfaceContainerHigh = Color(0xFF18232E),
    surfaceContainerHighest = Color(0xFF1F2C39),
    error = ErrRed,
    onError = Color(0xFF3B0000),
    outline = Color(0xFF3B4C5E),
    outlineVariant = Color(0xFF273544),
    surfaceTint = AccentBlue,
)

private val DockerDroidTypography = Typography(
    titleLarge = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontSize = 17.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.1.sp,
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    bodyLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 17.sp,
        fontWeight = FontWeight.Normal,
    ),
    labelLarge = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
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
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(22.dp),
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
