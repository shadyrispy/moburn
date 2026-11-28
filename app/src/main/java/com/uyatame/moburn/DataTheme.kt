package com.uyatame.moburn

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * データディスク専用アプリの配色。「焼く」ための道具らしく、
 * 近黒のグラファイトに琥珀色を一点だけ効かせる。
 */
private val DataDarkColors = darkColorScheme(
    primary = Color(0xFFFFB35C),
    onPrimary = Color(0xFF2B1704),
    primaryContainer = Color(0xFF4A2E12),
    onPrimaryContainer = Color(0xFFFFD9AE),
    secondary = Color(0xFF7FD1C7),
    onSecondary = Color(0xFF06201D),
    secondaryContainer = Color(0xFF1E3A36),
    onSecondaryContainer = Color(0xFFB8EFE7),
    tertiary = Color(0xFFB9C6FF),
    onTertiary = Color(0xFF12204A),
    tertiaryContainer = Color(0xFF27345E),
    onTertiaryContainer = Color(0xFFDBE1FF),
    background = Color(0xFF0B0D11),
    onBackground = Color(0xFFF4F1EA),
    surface = Color(0xFF12161D),
    onSurface = Color(0xFFF4F1EA),
    surfaceVariant = Color(0xFF1A2029),
    onSurfaceVariant = Color(0xFF9AA3B2),
    outline = Color(0xFF2A3240),
    outlineVariant = Color(0xFF20262F),
    error = Color(0xFFFF8A80),
    onError = Color(0xFF2B0505),
    errorContainer = Color(0xFF3A1515),
    onErrorContainer = Color(0xFFFFDAD6),
    inverseSurface = Color(0xFFF4F1EA),
    inverseOnSurface = Color(0xFF12161D),
    inversePrimary = Color(0xFF8A4E0B),
    surfaceDim = Color(0xFF0B0D11),
    surfaceBright = Color(0xFF2A303A),
    surfaceContainerLowest = Color(0xFF0A0C10),
    surfaceContainerLow = Color(0xFF10141A),
    surfaceContainer = Color(0xFF151A21),
    surfaceContainerHigh = Color(0xFF1A2029),
    surfaceContainerHighest = Color(0xFF222933),
)

private val DataLightColors = lightColorScheme(
    primary = Color(0xFF9A4E00),
    onPrimary = Color(0xFFFFF7EF),
    primaryContainer = Color(0xFFFFDDB8),
    onPrimaryContainer = Color(0xFF301A00),
    secondary = Color(0xFF1F6F66),
    onSecondary = Color(0xFFF0FFFC),
    secondaryContainer = Color(0xFFB8EFE7),
    onSecondaryContainer = Color(0xFF06201D),
    background = Color(0xFFF8F5EF),
    onBackground = Color(0xFF1C1A17),
    surface = Color(0xFFFFFDF9),
    onSurface = Color(0xFF1C1A17),
    surfaceVariant = Color(0xFFF0EBE2),
    onSurfaceVariant = Color(0xFF6F685D),
    outline = Color(0xFFD6CFC2),
    outlineVariant = Color(0xFFE5DED3),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
    inverseSurface = Color(0xFF1C1A17),
    inverseOnSurface = Color(0xFFF8F5EF),
    inversePrimary = Color(0xFFFFB35C),
    surfaceDim = Color(0xFFE3DED5),
    surfaceBright = Color(0xFFFFFDF9),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFBF8F2),
    surfaceContainer = Color(0xFFF4F0E8),
    surfaceContainerHigh = Color(0xFFEFEAE1),
    surfaceContainerHighest = Color(0xFFE9E3D9),
)

@Composable
fun DataTheme(dark: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (dark) DataDarkColors else DataLightColors,
        content = content,
    )
}