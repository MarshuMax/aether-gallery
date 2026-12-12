package com.midrive.gallery.ui.theme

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

// HyperOS 4 Sky Blue & Semantic Status Palette
val HyperOsBlue = Color(0xFF0D84FF)
val HyperOsBlueDark = Color(0xFF3B9BFF)
val CloudOnlyBlue = Color(0xFF1677FF)
val LocalOnlyAmber = Color(0xFFF59E0B)
val BothGreen = Color(0xFF10B981)
val DangerRed = Color(0xFFEF4444)

@Immutable
data class GallerySemanticColors(
    val cloudOnly: Color,
    val cloudOnlyContainer: Color,
    val onCloudOnlyContainer: Color,
    val localOnly: Color,
    val localOnlyContainer: Color,
    val onLocalOnlyContainer: Color,
    val both: Color,
    val bothContainer: Color,
    val onBothContainer: Color,
    val danger: Color,
    val dangerContainer: Color,
    val onDangerContainer: Color,
    val cardSurface: Color,
    val subtleDivider: Color,
    val glassSurface: Color,
    val glassBorder: Color,
    val glassOnSurface: Color,
    val glassOnSurfaceMuted: Color,
)

private val LightGallerySemantics = GallerySemanticColors(
    cloudOnly = CloudOnlyBlue,
    cloudOnlyContainer = Color(0xFFEAF3FF),
    onCloudOnlyContainer = Color(0xFF0B4DB3),
    localOnly = LocalOnlyAmber,
    localOnlyContainer = Color(0xFFFFF6E5),
    onLocalOnlyContainer = Color(0xFF9A5B00),
    both = BothGreen,
    bothContainer = Color(0xFFE7F9F1),
    onBothContainer = Color(0xFF086B4A),
    danger = DangerRed,
    dangerContainer = Color(0xFFFEECEC),
    onDangerContainer = Color(0xFFB91C1C),
    cardSurface = Color(0xFFFFFFFF),
    subtleDivider = Color(0xFFECEFF4),
    glassSurface = Color(0xEBF7F8FA),
    glassBorder = Color(0x22000000),
    glassOnSurface = Color(0xFF111418),
    glassOnSurfaceMuted = Color(0xFF6B7280),
)

private val DarkGallerySemantics = GallerySemanticColors(
    cloudOnly = Color(0xFF4C9AFF),
    cloudOnlyContainer = Color(0xFF0E294D),
    onCloudOnlyContainer = Color(0xFFB8D9FF),
    localOnly = Color(0xFFFBBF24),
    localOnlyContainer = Color(0xFF3A2A0A),
    onLocalOnlyContainer = Color(0xFFFDE68A),
    both = Color(0xFF34D399),
    bothContainer = Color(0xFF0A3325),
    onBothContainer = Color(0xFFA7F3D0),
    danger = Color(0xFFF87171),
    dangerContainer = Color(0xFF3F1519),
    onDangerContainer = Color(0xFFFECACA),
    cardSurface = Color(0xFF14161B),
    subtleDivider = Color(0xFF232730),
    glassSurface = Color(0xE01A1D24),
    glassBorder = Color(0x28FFFFFF),
    glassOnSurface = Color(0xFFF5F7FA),
    glassOnSurfaceMuted = Color(0xFF9CA3AF),
)

val LocalGallerySemantics = staticCompositionLocalOf { LightGallerySemantics }

// Pure crisp white HyperOS 4 Gallery light canvas
private val LightColorScheme = lightColorScheme(
    primary = HyperOsBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE3F0FF),
    onPrimaryContainer = Color(0xFF00316B),
    secondary = Color(0xFF4A5B70),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFEDF1F7),
    onSecondaryContainer = Color(0xFF1A2838),
    tertiary = BothGreen,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFD9F7EB),
    onTertiaryContainer = Color(0xFF064E3B),
    error = DangerRed,
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF991B1B),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF111418),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF111418),
    surfaceVariant = Color(0xFFF2F4F7),
    onSurfaceVariant = Color(0xFF646C79),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAFAFC),
    surfaceContainer = Color(0xFFF4F6F9),
    surfaceContainerHigh = Color(0xFFECEFF4),
    surfaceContainerHighest = Color(0xFFE4E8F0),
    outline = Color(0xFFD2D8E2),
    outlineVariant = Color(0xFFE8ECF2),
)

// Pure OLED black HyperOS 4 Gallery dark canvas
private val DarkColorScheme = darkColorScheme(
    primary = HyperOsBlueDark,
    onPrimary = Color(0xFF002756),
    primaryContainer = Color(0xFF0A3A75),
    onPrimaryContainer = Color(0xFFD6E8FF),
    secondary = Color(0xFFA7BBD4),
    onSecondary = Color(0xFF1B2B3F),
    secondaryContainer = Color(0xFF202530),
    onSecondaryContainer = Color(0xFFD9E6F7),
    tertiary = Color(0xFF34D399),
    onTertiary = Color(0xFF003825),
    tertiaryContainer = Color(0xFF0A4733),
    onTertiaryContainer = Color(0xFFA7F3D0),
    error = Color(0xFFF87171),
    onError = Color(0xFF560A0A),
    errorContainer = Color(0xFF5B1419),
    onErrorContainer = Color(0xFFFECACA),
    background = Color(0xFF000000),
    onBackground = Color(0xFFF5F7FA),
    surface = Color(0xFF000000),
    onSurface = Color(0xFFF5F7FA),
    surfaceVariant = Color(0xFF171A21),
    onSurfaceVariant = Color(0xFF949CA8),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF0E1014),
    surfaceContainer = Color(0xFF15181F),
    surfaceContainerHigh = Color(0xFF1C2029),
    surfaceContainerHighest = Color(0xFF242934),
    outline = Color(0xFF323845),
    outlineVariant = Color(0xFF20252F),
)

private val GalleryTypography = Typography(
    headlineMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.4).sp,
    ),
    headlineSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodyLarge = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 19.sp,
    ),
    bodySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        lineHeight = 14.sp,
    ),
)

@Composable
fun MiDriveGalleryTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    val semantics = if (darkTheme) DarkGallerySemantics else LightGallerySemantics

    CompositionLocalProvider(LocalGallerySemantics provides semantics) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = GalleryTypography,
            content = content,
        )
    }
}
