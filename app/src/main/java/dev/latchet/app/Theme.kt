package dev.latchet.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// The panel's design tokens: warm neutrals, persimmon for actions and selection, status colours only for state.
private val light = lightColorScheme(
    primary = Color(0xFF933915),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFECE1),
    onPrimaryContainer = Color(0xFF5C2410),
    inversePrimary = Color(0xFFFFA97B),
    secondary = Color(0xFF933915),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFECE1),
    onSecondaryContainer = Color(0xFF5C2410),
    tertiary = Color(0xFF006E3B),
    onTertiary = Color.White,
    background = Color(0xFFFBF9F7),
    onBackground = Color(0xFF191714),
    surface = Color(0xFFFBF9F7),
    onSurface = Color(0xFF191714),
    surfaceVariant = Color(0xFFECE8E5),
    onSurfaceVariant = Color(0xFF55504D),
    surfaceTint = Color(0xFFFBF9F7),
    inverseSurface = Color(0xFF2E2A27),
    inverseOnSurface = Color(0xFFF5F3F1),
    error = Color(0xFFB01C2E),
    onError = Color.White,
    errorContainer = Color(0xFFFFEBE9),
    onErrorContainer = Color(0xFF5C0A12),
    outline = Color(0xFF7D7874),
    outlineVariant = Color(0xFFE4E1DE),
    surfaceBright = Color(0xFFFBF9F7),
    surfaceDim = Color(0xFFE4E1DE),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF8F5F3),
    surfaceContainer = Color(0xFFF5F3F1),
    surfaceContainerHigh = Color(0xFFF1EEEB),
    surfaceContainerHighest = Color(0xFFECE8E5),
)

private val dark = darkColorScheme(
    primary = Color(0xFFFFA97B),
    onPrimary = Color(0xFF4A1C06),
    primaryContainer = Color(0xFF3A2217),
    onPrimaryContainer = Color(0xFFFFDBCB),
    inversePrimary = Color(0xFF933915),
    secondary = Color(0xFFFFA97B),
    onSecondary = Color(0xFF4A1C06),
    secondaryContainer = Color(0xFF3A2217),
    onSecondaryContainer = Color(0xFFFFDBCB),
    tertiary = Color(0xFF70CB92),
    onTertiary = Color(0xFF00391C),
    background = Color(0xFF0D0B0A),
    onBackground = Color(0xFFF0EFED),
    surface = Color(0xFF0D0B0A),
    onSurface = Color(0xFFF0EFED),
    surfaceVariant = Color(0xFF2B2826),
    onSurfaceVariant = Color(0xFFB2AFAB),
    surfaceTint = Color(0xFF0D0B0A),
    inverseSurface = Color(0xFFF0EFED),
    inverseOnSurface = Color(0xFF1B1917),
    error = Color(0xFFFF8785),
    onError = Color(0xFF5C0A10),
    errorContainer = Color(0xFF391918),
    onErrorContainer = Color(0xFFFFDAD8),
    outline = Color(0xFF8A8682),
    outlineVariant = Color(0xFF33302D),
    surfaceBright = Color(0xFF2B2826),
    surfaceDim = Color(0xFF0D0B0A),
    surfaceContainerLowest = Color(0xFF0A0908),
    surfaceContainerLow = Color(0xFF141211),
    surfaceContainer = Color(0xFF1B1917),
    surfaceContainerHigh = Color(0xFF23201E),
    surfaceContainerHighest = Color(0xFF2B2826),
)

/** Online and success. */
internal val okColor @Composable get() = if (isSystemInDarkTheme()) Color(0xFF70CB92) else Color(0xFF006E3B)

/** Needs attention. */
internal val warnColor @Composable get() = if (isSystemInDarkTheme()) Color(0xFFE5BF6D) else Color(0xFF916508)

@Composable
internal fun LatchetTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) dark else light, content = content)
}
