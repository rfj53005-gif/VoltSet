package io.voltset.sm8850.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

@Immutable
internal data class VoltSetSemanticColors(
    val goodContainer: Color,
    val onGoodContainer: Color,
    val goodAccent: Color,
    val warnContainer: Color,
    val onWarnContainer: Color,
    val warnBorder: Color,
    val dangerContainer: Color,
    val onDangerContainer: Color,
    val dangerAccent: Color,
    val subtleBorder: Color,
    val trackBackground: Color,
)

private val LightSemanticColors = VoltSetSemanticColors(
    goodContainer = Color(0xFFE6F6EE),
    onGoodContainer = Color(0xFF0A5C38),
    goodAccent = Color(0xFF15803D),
    warnContainer = Color(0xFFFFF4DE),
    onWarnContainer = Color(0xFF7A4100),
    warnBorder = Color(0xFFE5A93B),
    dangerContainer = Color(0xFFFDECEC),
    onDangerContainer = Color(0xFF8C1D18),
    dangerAccent = Color(0xFFC62828),
    subtleBorder = Color(0xFFCEDDE0),
    trackBackground = Color(0xFFE5EFF2),
)

private val DarkSemanticColors = VoltSetSemanticColors(
    goodContainer = Color(0xFF0F3524),
    onGoodContainer = Color(0xFF8CE2B3),
    goodAccent = Color(0xFF4ADE80),
    warnContainer = Color(0xFF3A280A),
    onWarnContainer = Color(0xFFFCD38D),
    warnBorder = Color(0xFFD97706),
    dangerContainer = Color(0xFF3F1616),
    onDangerContainer = Color(0xFFFCA5A5),
    dangerAccent = Color(0xFFF87171),
    subtleBorder = Color(0xFF334750),
    trackBackground = Color(0xFF243841),
)

internal val LocalVoltSetColors = staticCompositionLocalOf { LightSemanticColors }

// Cool neutral surfaces keep the readouts in focus, with teal reserved for the
// selected control and amber/red reserved for warnings and errors.
internal val LightScheme = lightColorScheme(
    primary = Color(0xFF00665D),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFCBEFE7),
    onPrimaryContainer = Color(0xFF073C36),
    secondary = Color(0xFF345E85),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD9E9FA),
    onSecondaryContainer = Color(0xFF193A59),
    background = Color(0xFFF1F5F6),
    onBackground = Color(0xFF13262D),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF13262D),
    surfaceVariant = Color(0xFFEAF1F3),
    onSurfaceVariant = Color(0xFF465D65),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF6F9FA),
    surfaceContainer = Color(0xFFEBF2F4),
    surfaceContainerHigh = Color(0xFFE2ECEF),
    surfaceContainerHighest = Color(0xFFD8E5E9),
    outline = Color(0xFF637C85),
    outlineVariant = Color(0xFFC6D5D9),
    error = Color(0xFFAA2822),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFDECEC),
    onErrorContainer = Color(0xFF8C1D18),
)

internal val DarkScheme = darkColorScheme(
    primary = Color(0xFF82DBCA),
    onPrimary = Color(0xFF00382F),
    primaryContainer = Color(0xFF123D39),
    onPrimaryContainer = Color(0xFFAEF3E2),
    secondary = Color(0xFFADCDEB),
    onSecondary = Color(0xFF193A59),
    secondaryContainer = Color(0xFF233E59),
    onSecondaryContainer = Color(0xFFD2E8FB),
    background = Color(0xFF0C1519),
    onBackground = Color(0xFFE6F0F3),
    surface = Color(0xFF131F25),
    onSurface = Color(0xFFE6F0F3),
    surfaceVariant = Color(0xFF1C2E36),
    onSurfaceVariant = Color(0xFFB2C8D0),
    surfaceContainerLowest = Color(0xFF0F191E),
    surfaceContainerLow = Color(0xFF152229),
    surfaceContainer = Color(0xFF1B2A31),
    surfaceContainerHigh = Color(0xFF21343D),
    surfaceContainerHighest = Color(0xFF2B414B),
    outline = Color(0xFF7E99A4),
    outlineVariant = Color(0xFF354A53),
    error = Color(0xFFFFB4A9),
    onError = Color(0xFF660000),
    errorContainer = Color(0xFF3F1616),
    onErrorContainer = Color(0xFFFFB4A9),
)

private val DefaultTypography = Typography()
private val VoltSetTypography = DefaultTypography.copy(
    displaySmall = DefaultTypography.displaySmall.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
    titleLarge = DefaultTypography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    titleMedium = DefaultTypography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
    labelLarge = DefaultTypography.labelLarge.copy(letterSpacing = 0.sp),
    labelMedium = DefaultTypography.labelMedium.copy(letterSpacing = 0.sp),
    labelSmall = DefaultTypography.labelSmall.copy(letterSpacing = 0.sp),
)

internal val TabularStyle = TextStyle(fontFeatureSettings = "tnum")

@Composable
internal fun VoltSetTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val scheme = if (darkTheme) DarkScheme else LightScheme
    val semantic = if (darkTheme) DarkSemanticColors else LightSemanticColors
    val glass = if (darkTheme) DarkInstrumentGlass else LightInstrumentGlass
    CompositionLocalProvider(
        LocalVoltSetColors provides semantic,
        LocalInstrumentGlass provides glass,
    ) {
        MaterialTheme(
            colorScheme = scheme,
            typography = VoltSetTypography,
            content = content,
        )
    }
}
