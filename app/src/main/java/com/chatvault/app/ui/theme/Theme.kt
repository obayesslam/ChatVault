package com.chatvault.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColorScheme = lightColorScheme(
    primary = DeepGreen,
    onPrimary = Color.White,
    primaryContainer = DeepGreenContainer,
    onPrimaryContainer = DeepGreen,
    secondary = ClayAccent,
    onSecondary = Color.White,
    error = MutedRed,
    onError = Color.White,
    background = PaperBackground,
    surface = PaperSurface,
    surfaceVariant = PaperSurfaceVariant,
    outline = PaperBorder,
    onBackground = WarmInk,
    onSurface = WarmInk,
    onSurfaceVariant = WarmInkSecondary
)

private val DarkColorScheme = darkColorScheme(
    primary = DeepGreenDark,
    onPrimary = Color(0xFF12231E),
    primaryContainer = Color(0xFF223D35),
    onPrimaryContainer = Color(0xFFD5E6DE),
    secondary = ClayAccent,
    onSecondary = Color(0xFF1C1B18),
    error = Color(0xFFD96B63),
    onError = Color(0xFF1C1B18),
    background = CharcoalBackground,
    surface = CharcoalSurface,
    surfaceVariant = CharcoalSurfaceVariant,
    outline = CharcoalBorder,
    onBackground = CharcoalInk,
    onSurface = CharcoalInk,
    onSurfaceVariant = CharcoalInkSecondary
)

@Composable
fun ChatVaultTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = ChatVaultTypography,
        content = content
    )
}
