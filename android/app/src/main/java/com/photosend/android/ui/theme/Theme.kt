package com.photosend.android.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF1E5EFF),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCE6FF),
    onPrimaryContainer = Color(0xFF001B5A),
    secondary = Color(0xFF4F5E7B),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD8E2F8),
    onSecondaryContainer = Color(0xFF101C32),
    background = Color(0xFFF7F8FB),
    onBackground = Color(0xFF141821),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF141821),
    surfaceVariant = Color(0xFFEEF1F7),
    onSurfaceVariant = Color(0xFF4A5365),
    outline = Color(0xFFC5CCD9),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF8AB0FF),
    onPrimary = Color(0xFF002B84),
    primaryContainer = Color(0xFF003FA8),
    onPrimaryContainer = Color(0xFFDCE6FF),
    secondary = Color(0xFFB7C6E6),
    onSecondary = Color(0xFF21304B),
    secondaryContainer = Color(0xFF374763),
    onSecondaryContainer = Color(0xFFD8E2F8),
    background = Color(0xFF0F131A),
    onBackground = Color(0xFFE3E7F0),
    surface = Color(0xFF161B24),
    onSurface = Color(0xFFE3E7F0),
    surfaceVariant = Color(0xFF222936),
    onSurfaceVariant = Color(0xFFB7C0D1),
    outline = Color(0xFF444D5E),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
)

@Composable
fun PhotoSendTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme,
        content = content,
    )
}
