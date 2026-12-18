package com.s1scope.mobile.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Semantic accents used alongside the Material color scheme on Night Dash. */
object NightDash {
    val Warning = Color(0xFFF3B955)
    val Success = Color(0xFF3EE0A8)
    val Info = Color(0xFF58C8F2)
    val Danger = Color(0xFFFF7A7A)
}

private val LightColors = lightColorScheme(
    primary = Color(0xFF006C4C),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF89F8C7),
    onPrimaryContainer = Color(0xFF002114),
    secondary = Color(0xFF4D6357),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCFE9D9),
    onSecondaryContainer = Color(0xFF0A1F16),
    tertiary = Color(0xFF3D6373),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFC1E8FB),
    onTertiaryContainer = Color(0xFF001F29),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFFBF8F5),
    onBackground = Color(0xFF191C1A),
    surface = Color(0xFFFBF8F5),
    onSurface = Color(0xFF191C1A),
    surfaceVariant = Color(0xFFDBE5DD),
    onSurfaceVariant = Color(0xFF404944),
)

/** Night Dash: deep charcoal, slate cards, electric cyan-green telemetry accents. */
private val NightDashColors = darkColorScheme(
    primary = Color(0xFF3EE0A8),
    onPrimary = Color(0xFF032019),
    primaryContainer = Color(0xFF123C30),
    onPrimaryContainer = Color(0xFFA7F5DB),
    secondary = Color(0xFF9DB4C0),
    onSecondary = Color(0xFF10222B),
    secondaryContainer = Color(0xFF243741),
    onSecondaryContainer = Color(0xFFD3E5EE),
    tertiary = Color(0xFF58C8F2),
    onTertiary = Color(0xFF052633),
    tertiaryContainer = Color(0xFF123D4D),
    onTertiaryContainer = Color(0xFFBDECFF),
    error = Color(0xFFFF7A7A),
    onError = Color(0xFF3B0000),
    errorContainer = Color(0xFF5A1E1E),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0B1014),
    onBackground = Color(0xFFE7EEF2),
    surface = Color(0xFF0B1014),
    onSurface = Color(0xFFE7EEF2),
    surfaceVariant = Color(0xFF1B252E),
    onSurfaceVariant = Color(0xFF9DADB9),
    outline = Color(0xFF61717D),
    outlineVariant = Color(0xFF2C3943),
    surfaceDim = Color(0xFF080C10),
    surfaceBright = Color(0xFF28343D),
    surfaceContainerLowest = Color(0xFF080C10),
    surfaceContainerLow = Color(0xFF10171C),
    surfaceContainer = Color(0xFF141C23),
    surfaceContainerHigh = Color(0xFF1A242C),
    surfaceContainerHighest = Color(0xFF1F2A33),
    scrim = Color(0xFF000000),
    inverseSurface = Color(0xFFDDE5EA),
    inverseOnSurface = Color(0xFF162027),
    inversePrimary = Color(0xFF006C4C),
)

private val NightDashShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(26.dp),
)

private val BaseTypography = Typography()
private val NightDashTypography = BaseTypography.copy(
    headlineLarge = BaseTypography.headlineLarge.copy(fontWeight = FontWeight.Bold),
    headlineMedium = BaseTypography.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
    titleMedium = BaseTypography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
)

@Composable
fun S1ScopeTheme(
    // Night Dash is the app's visual direction; callers can still ask for
    // the light scheme explicitly in previews/tests.
    darkTheme: Boolean = true,
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) NightDashColors else LightColors,
        shapes = NightDashShapes,
        typography = NightDashTypography,
        content = content,
    )
}
