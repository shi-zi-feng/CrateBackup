package io.cratebackup.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * CrateBackup 卡通纸箱工坊 Material 3 浅色配色方案。
 */
private val CrateLightColorScheme = lightColorScheme(
    primary = CrateColors.CardboardMid,
    onPrimary = Color.White,
    primaryContainer = CrateColors.CardboardLight,
    onPrimaryContainer = CrateColors.InkOutline,
    secondary = CrateColors.TapeAmber,
    onSecondary = CrateColors.InkOutline,
    secondaryContainer = CrateColors.KraftPaperDeep,
    onSecondaryContainer = CrateColors.InkOutline,
    tertiary = CrateColors.AcrylicCyan,
    onTertiary = CrateColors.InkOutline,
    tertiaryContainer = CrateColors.StampGreenLight,
    onTertiaryContainer = CrateColors.InkOutline,
    background = CrateColors.KraftPaperLight,
    onBackground = CrateColors.InkOutline,
    surface = CrateColors.KraftPaperSurface,
    onSurface = CrateColors.InkOutline,
    surfaceVariant = CrateColors.CreamCard,
    onSurfaceVariant = CrateColors.InkSecondary,
    outline = CrateColors.InkOutline,
    outlineVariant = CrateColors.CardboardDark,
    error = CrateColors.DangerRed,
    onError = Color.White,
    errorContainer = CrateColors.DangerRedLight,
    onErrorContainer = CrateColors.DangerRed
)

/**
 * 卡通纸箱工坊圆润字体排版体系，突出标题厚重感与数据等宽易读性。
 */
private val CrateTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Black,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        color = CrateColors.InkOutline
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        color = CrateColors.InkOutline
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        color = CrateColors.InkOutline
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        color = CrateColors.InkOutline
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = CrateColors.InkOutline
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = CrateColors.InkSecondary
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = CrateColors.InkOutline
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        color = CrateColors.InkSecondary
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 10.sp,
        lineHeight = 13.sp,
        color = CrateColors.InkSecondary
    )
)

/**
 * 卡通圆角形状集合。
 */
private val CrateShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

/**
 * CrateBackup 全局主题入口 Composable。
 *
 * @param content 主题包裹的子界面内容。
 */
@Composable
fun CrateBackupTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = CrateLightColorScheme,
        typography = CrateTypography,
        shapes = CrateShapes,
        content = content
    )
}
