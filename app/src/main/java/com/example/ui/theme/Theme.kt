package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val LightColorScheme = lightColorScheme(
    primary = TealDeep,
    onPrimary = Color.White,
    primaryContainer = AquaSoft,
    onPrimaryContainer = Color(0xFF062C30),
    secondary = TealBright,
    onSecondary = Color.White,
    secondaryContainer = PorcelainVariant,
    onSecondaryContainer = InkPrimary,
    tertiary = OnlineGreen,
    onTertiary = Color.White,
    background = PorcelainBg,
    onBackground = InkPrimary,
    surface = PorcelainSurface,
    onSurface = InkPrimary,
    surfaceVariant = PorcelainVariant,
    onSurfaceVariant = InkSecondary,
    outline = HairlineLight,
    outlineVariant = Color(0xFFE3ECEE),
    error = ErrorCrimson,
    onError = Color.White,
    errorContainer = ErrorContainerLight,
    onErrorContainer = Color(0xFF7A1C1C),
)

private val DarkColorScheme = darkColorScheme(
    primary = AquaSignal,
    onPrimary = Color(0xFF042A2E),
    primaryContainer = Color(0xFF104B51),
    onPrimaryContainer = Color(0xFFCCF5F0),
    secondary = TealBright,
    onSecondary = Color.White,
    secondaryContainer = ObsidianVariant,
    onSecondaryContainer = DarkInkPrimary,
    tertiary = OnlineGreen,
    onTertiary = Color.Black,
    background = ObsidianBg,
    onBackground = DarkInkPrimary,
    surface = ObsidianSurface,
    onSurface = DarkInkPrimary,
    surfaceVariant = ObsidianVariant,
    onSurfaceVariant = DarkInkSecondary,
    outline = HairlineDark,
    outlineVariant = Color(0xFF1D2E34),
    error = Color(0xFFFF7A7A),
    onError = Color(0xFF420000),
    errorContainer = ErrorContainerDark,
    onErrorContainer = Color(0xFFFFDAD6),
)

@Immutable
data class MakadonExtendedColors(
    val outgoingBubble: Color,
    val outgoingText: Color,
    val incomingBubble: Color,
    val chatBackdrop: Color,
    val onlineIndicator: Color,
    val unreadBadge: Color,
    val readReceipt: Color,
    val warningBanner: Color,
    val subtleMeta: Color,
)

private val LightExtendedColors = MakadonExtendedColors(
    outgoingBubble = OutgoingBubbleLight,
    outgoingText = OutgoingTextLight,
    incomingBubble = IncomingBubbleLight,
    chatBackdrop = ChatBackdropLight,
    onlineIndicator = OnlineGreen,
    unreadBadge = UnreadBadgeLight,
    readReceipt = ReadReceiptLight,
    warningBanner = WarningAmber,
    subtleMeta = InkSecondary,
)

private val DarkExtendedColors = MakadonExtendedColors(
    outgoingBubble = OutgoingBubbleDark,
    outgoingText = OutgoingTextDark,
    incomingBubble = IncomingBubbleDark,
    chatBackdrop = ChatBackdropDark,
    onlineIndicator = OnlineGreen,
    unreadBadge = UnreadBadgeDark,
    readReceipt = ReadReceiptDark,
    warningBanner = WarningAmber,
    subtleMeta = DarkInkSecondary,
)

val LocalMakadonColors = staticCompositionLocalOf { LightExtendedColors }

val MakadonShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

enum class ThemeMode { SYSTEM, LIGHT, DARK }

@Composable
fun MakadonTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    val extendedColors = if (darkTheme) DarkExtendedColors else LightExtendedColors

    CompositionLocalProvider(LocalMakadonColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = AppTypography,
            shapes = MakadonShapes,
            content = content,
        )
    }
}

object MakadonThemeExtras {
    val colors: MakadonExtendedColors
        @Composable get() = LocalMakadonColors.current
}
