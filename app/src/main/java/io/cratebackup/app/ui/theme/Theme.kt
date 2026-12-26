package io.cratebackup.app.ui.theme

import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.cratebackup.app.domain.AppThemeStyle

/**
 * 语义化双主题高对比辅助色板（自动覆盖 卡通浅色 / 卡通深色 / MD3浅色 / MD3深色 四种状态）。
 *
 * @property borderColor 卡片与按钮描边色。
 * @property shadowColor 卡通模式硬投影色。
 * @property successContainer 成功/完整数据/保登录态徽章背景色。
 * @property onSuccessContainer 成功徽章高对比前景色。
 * @property violetContainer 分身应用徽章背景色。
 * @property onVioletContainer 分身应用徽章前景色。
 * @property cyanContainer 加密/活跃扫描徽章背景色。
 * @property onCyanContainer 加密徽章前景色。
 * @property accentContainer 主题强调色容器（如选中态/琥珀高亮）。
 * @property onAccentContainer 强调色容器上的高对比文字色。
 * @property mutedText 弱化辅助提示文字色（深浅色均满足可读性对比）。
 */
@Immutable
data class CrateSemanticColors(
    val borderColor: Color,
    val shadowColor: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val violetContainer: Color,
    val onVioletContainer: Color,
    val cyanContainer: Color,
    val onCyanContainer: Color,
    val accentContainer: Color,
    val onAccentContainer: Color,
    val mutedText: Color
)

/**
 * 当前界面激活的主题风格 CompositionLocal（默认「卡通纸箱工坊」）。
 */
val LocalAppThemeStyle = staticCompositionLocalOf { AppThemeStyle.CARTOON_CRAFT }

/**
 * 当前主题与深浅色模式对应的语义高对比色板 CompositionLocal。
 */
val LocalCrateSemanticColors = staticCompositionLocalOf {
    CrateSemanticColors(
        borderColor = CrateColors.InkOutline,
        shadowColor = CrateColors.InkOutline,
        successContainer = CrateColors.StampGreenLight,
        onSuccessContainer = CrateColors.StampGreen,
        violetContainer = CrateColors.AcrylicViolet.copy(alpha = 0.24f),
        onVioletContainer = CrateColors.InkOutline,
        cyanContainer = CrateColors.AcrylicCyan.copy(alpha = 0.30f),
        onCyanContainer = CrateColors.InkOutline,
        accentContainer = CrateColors.TapeAmber,
        onAccentContainer = CrateColors.InkOutline,
        mutedText = CrateColors.InkMuted
    )
}

/**
 * CrateBackup 卡通纸箱工坊浅色配色方案（温暖牛皮纸 + 深浓缩咖啡墨色）。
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
    surfaceContainerLow = CrateColors.CreamCard,
    surfaceContainer = CrateColors.KraftPaperSurface,
    surfaceContainerHigh = CrateColors.KraftPaperDeep,
    outline = CrateColors.InkOutline,
    outlineVariant = CrateColors.CardboardDark,
    error = CrateColors.DangerRed,
    onError = Color.White,
    errorContainer = CrateColors.DangerRedLight,
    onErrorContainer = CrateColors.DangerRed
)

/**
 * CrateBackup 卡通纸箱工坊深色配色方案（温暖深胡桃木纸箱 + 暖奶白高对比文字）。
 */
private val CrateDarkColorScheme = darkColorScheme(
    primary = Color(0xFFE4AA6E),
    onPrimary = Color(0xFF28170A),
    primaryContainer = Color(0xFF5A3B1E),
    onPrimaryContainer = CrateColors.WarmCreamText,
    secondary = CrateColors.TapeAmber,
    onSecondary = Color(0xFF291B05),
    secondaryContainer = Color(0xFF473726),
    onSecondaryContainer = CrateColors.WarmCreamText,
    tertiary = CrateColors.AcrylicCyan,
    onTertiary = Color(0xFF062529),
    tertiaryContainer = CrateColors.StampGreenDarkBg,
    onTertiaryContainer = CrateColors.StampGreenDarkText,
    background = CrateColors.WalnutDarkBg,
    onBackground = CrateColors.WarmCreamText,
    surface = CrateColors.WalnutDarkSurface,
    onSurface = CrateColors.WarmCreamText,
    surfaceVariant = CrateColors.WalnutDarkHigh,
    onSurfaceVariant = CrateColors.WarmSandText,
    surfaceContainerLow = Color(0xFF241E19),
    surfaceContainer = CrateColors.WalnutDarkSurface,
    surfaceContainerHigh = CrateColors.WalnutDarkHigh,
    outline = Color(0xFF9C8571),
    outlineVariant = Color(0xFF554538),
    error = Color(0xFFFF8982),
    onError = Color(0xFF4D0B0B),
    errorContainer = Color(0xFF5C1E1E),
    onErrorContainer = Color(0xFFFFDAD6)
)

/**
 * Material Design 3 浅色兜底配色方案。
 */
private val Md3FallbackLightColorScheme = lightColorScheme(
    primary = Color(0xFF006A60),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF9DF2E5),
    onPrimaryContainer = Color(0xFF00201C),
    secondary = Color(0xFF4A635F),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCCE8E2),
    onSecondaryContainer = Color(0xFF06201C),
    tertiary = Color(0xFF456179),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFCCE5FF),
    onTertiaryContainer = Color(0xFF001E31),
    background = Color(0xFFF4FBF8),
    onBackground = Color(0xFF161D1C),
    surface = Color(0xFFF4FBF8),
    onSurface = Color(0xFF161D1C),
    surfaceVariant = Color(0xFFDAE5E2),
    onSurfaceVariant = Color(0xFF3F4947),
    outline = Color(0xFF6F7977),
    outlineVariant = Color(0xFFBEC9C6)
)

/**
 * Material Design 3 深色兜底配色方案。
 */
private val Md3FallbackDarkColorScheme = darkColorScheme(
    primary = Color(0xFF80D5C9),
    onPrimary = Color(0xFF003731),
    primaryContainer = Color(0xFF005048),
    onPrimaryContainer = Color(0xFF9DF2E5),
    secondary = Color(0xFFB1CCC6),
    onSecondary = Color(0xFF1C3531),
    secondaryContainer = Color(0xFF334B47),
    onSecondaryContainer = Color(0xFFCCE8E2),
    tertiary = Color(0xFFADC9E5),
    onTertiary = Color(0xFF153349),
    tertiaryContainer = Color(0xFF2D4961),
    onTertiaryContainer = Color(0xFFCCE5FF),
    background = Color(0xFF0E1514),
    onBackground = Color(0xFFDDE4E2),
    surface = Color(0xFF0E1514),
    onSurface = Color(0xFFDDE4E2),
    surfaceVariant = Color(0xFF3F4947),
    onSurfaceVariant = Color(0xFFBEC9C6),
    outline = Color(0xFF899390),
    outlineVariant = Color(0xFF3F4947)
)

/**
 * 字体排版体系（为数值与标签启用等宽表格数字 `tnum`，避免速率/体积/百分比实时刷新时水平抖动）。
 */
private val CrateTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Black,
        fontSize = 28.sp,
        lineHeight = 34.sp
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 22.sp,
        lineHeight = 28.sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        fontFeatureSettings = "tnum"
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        fontFeatureSettings = "tnum"
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontFeatureSettings = "tnum"
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontFeatureSettings = "tnum"
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontFeatureSettings = "tnum"
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 10.sp,
        lineHeight = 13.sp,
        fontFeatureSettings = "tnum"
    )
)

/**
 * 通用圆角形状集合。
 */
private val CrateShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

/**
 * 根据当前主题风格、深浅色与 [ColorScheme] 构建高对比语义色板。
 */
private fun buildSemanticColors(
    themeStyle: AppThemeStyle,
    darkTheme: Boolean,
    colorScheme: ColorScheme
): CrateSemanticColors = when {
    themeStyle == AppThemeStyle.MATERIAL_YOU -> CrateSemanticColors(
        borderColor = colorScheme.outlineVariant,
        shadowColor = Color.Transparent,
        successContainer = colorScheme.secondaryContainer,
        onSuccessContainer = colorScheme.onSecondaryContainer,
        violetContainer = colorScheme.tertiaryContainer,
        onVioletContainer = colorScheme.onTertiaryContainer,
        cyanContainer = colorScheme.primaryContainer,
        onCyanContainer = colorScheme.onPrimaryContainer,
        accentContainer = colorScheme.primaryContainer,
        onAccentContainer = colorScheme.onPrimaryContainer,
        mutedText = colorScheme.onSurfaceVariant
    )

    darkTheme -> CrateSemanticColors(
        borderColor = Color(0xFF7D6652),
        shadowColor = Color(0xFF0D0A08),
        successContainer = CrateColors.StampGreenDarkBg,
        onSuccessContainer = CrateColors.StampGreenDarkText,
        violetContainer = Color(0xFF392B5A),
        onVioletContainer = Color(0xFFDCCEFF),
        cyanContainer = Color(0xFF173A40),
        onCyanContainer = Color(0xFF9DF0F8),
        accentContainer = CrateColors.TapeAmber,
        onAccentContainer = Color(0xFF291B05),
        mutedText = CrateColors.WarmSandText
    )

    else -> CrateSemanticColors(
        borderColor = CrateColors.InkOutline,
        shadowColor = CrateColors.InkOutline,
        successContainer = CrateColors.StampGreenLight,
        onSuccessContainer = CrateColors.StampGreen,
        violetContainer = CrateColors.AcrylicViolet.copy(alpha = 0.24f),
        onVioletContainer = CrateColors.InkOutline,
        cyanContainer = CrateColors.AcrylicCyan.copy(alpha = 0.30f),
        onCyanContainer = CrateColors.InkOutline,
        accentContainer = CrateColors.TapeAmber,
        onAccentContainer = CrateColors.InkOutline,
        mutedText = CrateColors.InkMuted
    )
}

/**
 * 使用统一颜色动画规格平滑插值单个主题色槽位。
 *
 * @param target 目标颜色。
 * @param spec 动画规格（减弱动效时为 `snap()`）。
 * @param label Compose 动画调试标签。
 * @return 当前帧插值后的颜色。
 */
@Composable
private fun animatedThemeColor(
    target: Color,
    spec: FiniteAnimationSpec<Color>,
    label: String
): Color {
    val animated = animateColorAsState(
        targetValue = target,
        animationSpec = spec,
        label = label
    )
    return animated.value
}

/**
 * 平滑插值整套 Material 3 [ColorScheme] 色彩槽位，避免主题风格或深浅色切换时硬闪。
 *
 * @param target 目标配色方案。
 * @param spec 颜色过渡动画规格。
 * @return 当前帧插值后的 [ColorScheme]。
 */
@Composable
private fun animateColorScheme(
    target: ColorScheme,
    spec: FiniteAnimationSpec<Color>
): ColorScheme = target.copy(
    primary = animatedThemeColor(target.primary, spec, "schemePrimary"),
    onPrimary = animatedThemeColor(target.onPrimary, spec, "schemeOnPrimary"),
    primaryContainer = animatedThemeColor(target.primaryContainer, spec, "schemePrimaryContainer"),
    onPrimaryContainer = animatedThemeColor(target.onPrimaryContainer, spec, "schemeOnPrimaryContainer"),
    inversePrimary = animatedThemeColor(target.inversePrimary, spec, "schemeInversePrimary"),
    secondary = animatedThemeColor(target.secondary, spec, "schemeSecondary"),
    onSecondary = animatedThemeColor(target.onSecondary, spec, "schemeOnSecondary"),
    secondaryContainer = animatedThemeColor(target.secondaryContainer, spec, "schemeSecondaryContainer"),
    onSecondaryContainer = animatedThemeColor(target.onSecondaryContainer, spec, "schemeOnSecondaryContainer"),
    tertiary = animatedThemeColor(target.tertiary, spec, "schemeTertiary"),
    onTertiary = animatedThemeColor(target.onTertiary, spec, "schemeOnTertiary"),
    tertiaryContainer = animatedThemeColor(target.tertiaryContainer, spec, "schemeTertiaryContainer"),
    onTertiaryContainer = animatedThemeColor(target.onTertiaryContainer, spec, "schemeOnTertiaryContainer"),
    background = animatedThemeColor(target.background, spec, "schemeBackground"),
    onBackground = animatedThemeColor(target.onBackground, spec, "schemeOnBackground"),
    surface = animatedThemeColor(target.surface, spec, "schemeSurface"),
    onSurface = animatedThemeColor(target.onSurface, spec, "schemeOnSurface"),
    surfaceVariant = animatedThemeColor(target.surfaceVariant, spec, "schemeSurfaceVariant"),
    onSurfaceVariant = animatedThemeColor(target.onSurfaceVariant, spec, "schemeOnSurfaceVariant"),
    surfaceTint = animatedThemeColor(target.surfaceTint, spec, "schemeSurfaceTint"),
    inverseSurface = animatedThemeColor(target.inverseSurface, spec, "schemeInverseSurface"),
    inverseOnSurface = animatedThemeColor(target.inverseOnSurface, spec, "schemeInverseOnSurface"),
    error = animatedThemeColor(target.error, spec, "schemeError"),
    onError = animatedThemeColor(target.onError, spec, "schemeOnError"),
    errorContainer = animatedThemeColor(target.errorContainer, spec, "schemeErrorContainer"),
    onErrorContainer = animatedThemeColor(target.onErrorContainer, spec, "schemeOnErrorContainer"),
    outline = animatedThemeColor(target.outline, spec, "schemeOutline"),
    outlineVariant = animatedThemeColor(target.outlineVariant, spec, "schemeOutlineVariant"),
    scrim = animatedThemeColor(target.scrim, spec, "schemeScrim"),
    surfaceBright = animatedThemeColor(target.surfaceBright, spec, "schemeSurfaceBright"),
    surfaceDim = animatedThemeColor(target.surfaceDim, spec, "schemeSurfaceDim"),
    surfaceContainer = animatedThemeColor(target.surfaceContainer, spec, "schemeSurfaceContainer"),
    surfaceContainerHigh = animatedThemeColor(target.surfaceContainerHigh, spec, "schemeSurfaceContainerHigh"),
    surfaceContainerHighest = animatedThemeColor(target.surfaceContainerHighest, spec, "schemeSurfaceContainerHighest"),
    surfaceContainerLow = animatedThemeColor(target.surfaceContainerLow, spec, "schemeSurfaceContainerLow"),
    surfaceContainerLowest = animatedThemeColor(target.surfaceContainerLowest, spec, "schemeSurfaceContainerLowest")
)

/**
 * 平滑插值语义化辅助色板，确保描边、投影与徽章容器色与主配色同步过渡。
 *
 * @param target 目标语义色板。
 * @param spec 颜色过渡动画规格。
 * @return 当前帧插值后的 [CrateSemanticColors]。
 */
@Composable
private fun animateSemanticColors(
    target: CrateSemanticColors,
    spec: FiniteAnimationSpec<Color>
): CrateSemanticColors = target.copy(
    borderColor = animatedThemeColor(target.borderColor, spec, "semBorder"),
    shadowColor = animatedThemeColor(target.shadowColor, spec, "semShadow"),
    successContainer = animatedThemeColor(target.successContainer, spec, "semSuccessContainer"),
    onSuccessContainer = animatedThemeColor(target.onSuccessContainer, spec, "semOnSuccessContainer"),
    violetContainer = animatedThemeColor(target.violetContainer, spec, "semVioletContainer"),
    onVioletContainer = animatedThemeColor(target.onVioletContainer, spec, "semOnVioletContainer"),
    cyanContainer = animatedThemeColor(target.cyanContainer, spec, "semCyanContainer"),
    onCyanContainer = animatedThemeColor(target.onCyanContainer, spec, "semOnCyanContainer"),
    accentContainer = animatedThemeColor(target.accentContainer, spec, "semAccentContainer"),
    onAccentContainer = animatedThemeColor(target.onAccentContainer, spec, "semOnAccentContainer"),
    mutedText = animatedThemeColor(target.mutedText, spec, "semMutedText")
)

/**
 * CrateBackup 全局四态自适应主题入口 Composable。
 *
 * 完整支持以下四种视觉组合且全部满足 WCAG AA+ 高对比度，并在切换风格或深浅色时提供连续色彩过渡
 * （系统开启减弱动效时自动切换为瞬时更新）：
 * 1. `CARTOON_CRAFT` 浅色（暖牛皮纸 + 深墨线）
 * 2. `CARTOON_CRAFT` 深色（深胡桃木纸箱 + 暖奶白文字）
 * 3. `MATERIAL_YOU` 浅色（莫奈动态浅色 / MD3 浅色兜底）
 * 4. `MATERIAL_YOU` 深色（莫奈动态深色 / MD3 深色兜底）
 *
 * @param themeStyle 当前选中的界面主题风格。
 * @param darkTheme 系统是否处于深色模式。
 * @param content 主题包裹的子界面内容。
 */
@Composable
fun CrateBackupTheme(
    themeStyle: AppThemeStyle = AppThemeStyle.CARTOON_CRAFT,
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val reducedMotion = rememberReducedMotionEnabled()
    val themeColorSpec = MotionTokens.colorSpec(
        durationMillis = MotionTokens.DURATION_THEME,
        reducedMotion = reducedMotion
    )
    val targetColorScheme = when (themeStyle) {
        AppThemeStyle.CARTOON_CRAFT -> if (darkTheme) CrateDarkColorScheme else CrateLightColorScheme
        AppThemeStyle.MATERIAL_YOU -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            } else {
                if (darkTheme) Md3FallbackDarkColorScheme else Md3FallbackLightColorScheme
            }
        }
    }
    val targetSemantics = buildSemanticColors(themeStyle, darkTheme, targetColorScheme)
    val colorScheme = animateColorScheme(targetColorScheme, themeColorSpec)
    val semantics = animateSemanticColors(targetSemantics, themeColorSpec)

    // 在主题根节点统一注入减弱动效状态，供全树组件 O(1) 读取而无需各自监听系统设置。
    CompositionLocalProvider(
        LocalReducedMotionEnabled provides reducedMotion,
        LocalAppThemeStyle provides themeStyle,
        LocalCrateSemanticColors provides semantics
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = CrateTypography,
            shapes = CrateShapes,
            content = content
        )
    }
}
