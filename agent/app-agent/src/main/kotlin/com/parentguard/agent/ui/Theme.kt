package com.parentguard.agent.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val LightColors = lightColorScheme(
    primary = Color(0xFF2F8F83),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFCDEFE8),
    onPrimaryContainer = Color(0xFF1B2B33),
    secondary = Color(0xFFE9825C),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFE1D3),
    onSecondaryContainer = Color(0xFF3A2418),
    background = Color(0xFFF4FAF8),
    onBackground = Color(0xFF1C2B2D),
    surface = Color.White,
    onSurface = Color(0xFF1C2B2D),
    surfaceVariant = Color(0xFFE3F2EE),
    onSurfaceVariant = Color(0xFF4A5C5F),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFE3F2EE),
    surfaceContainerHigh = Color(0xFFE3F2EE),
    surfaceContainerHighest = Color(0xFFE3F2EE),
    outline = Color(0xFF8CA0A3),
    error = Color(0xFFC8504A)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF7FD1C4),
    onPrimary = Color(0xFF10211F),
    primaryContainer = Color(0xFF1F4E48),
    onPrimaryContainer = Color(0xFFDDEFEB),
    background = Color(0xFF121A1B),
    onBackground = Color(0xFFE3EEEE),
    surface = Color(0xFF182224),
    onSurface = Color(0xFFE3EEEE),
    surfaceVariant = Color(0xFF223033),
    onSurfaceVariant = Color(0xFFB5C6C8),
    surfaceContainer = Color(0xFF223033),
    surfaceContainerHigh = Color(0xFF223033),
    surfaceContainerHighest = Color(0xFF223033),
    error = Color(0xFFFF8A80)
)

private val FriendlyShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

private val base = Typography()
private val FriendlyTypography = Typography(
    headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 30.sp),
    titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
    bodyMedium = base.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp),
    bodySmall = base.bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp),
    labelLarge = base.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
)

/** Soft, rounded, light-first look shared in spirit by both ParentGuard apps. */
@Composable
fun ParentGuardAgentTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        shapes = FriendlyShapes,
        typography = FriendlyTypography,
        content = content
    )
}
