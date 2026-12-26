package io.cratebackup.app.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Material Design 3 卡片复用圆角形状，避免列表滑动重组时重复分配对象。 */
private val Md3CardShape = RoundedCornerShape(20.dp)

/** Material Design 3 标签胶囊复用圆角形状。 */
private val ChipShapeMd3 = RoundedCornerShape(12.dp)

/** 卡通纸箱工坊标签胶囊复用圆角形状。 */
private val ChipShapeCartoon = RoundedCornerShape(10.dp)

/** 应用图标容器复用圆角形状。 */
private val AppIconShape = RoundedCornerShape(12.dp)

/**
 * 线程局部本地日期时间格式化器缓存（按当前 [Locale] 自动失效重建），
 * 消除列表项重组期间反复构造 [SimpleDateFormat] 的 GC 抖动。
 */
private object TimestampFormatterCache {
    private val localFormatter = ThreadLocal<Pair<Locale, SimpleDateFormat>>()

    /**
     * 使用线程局部缓存的 `yyyy-MM-dd HH:mm` 格式化器格式化毫秒时间戳。
     *
     * @param epochMs 毫秒级时间戳。
     * @return 本地日期时间字符串。
     */
    fun format(epochMs: Long): String {
        val currentLocale = Locale.getDefault()
        val cached = localFormatter.get()
        val formatter = if (cached != null && cached.first == currentLocale) {
            cached.second
        } else {
            SimpleDateFormat("yyyy-MM-dd HH:mm", currentLocale).also {
                localFormatter.set(currentLocale to it)
            }
        }
        return formatter.format(Date(epochMs))
    }
}

/**
 * 将卡通浅色语义容器色自动映射到当前四态（卡通浅/深、MD3浅/深）的高对比表面色。
 */
@Composable
private fun resolveAdaptiveSurfaceColor(requestedColor: Color): Color {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    return when (requestedColor) {
        CrateColors.CreamCard -> scheme.surfaceContainerLow
        CrateColors.KraftPaperSurface -> scheme.surfaceContainer
        CrateColors.KraftPaperDeep -> scheme.surfaceContainerHigh
        CrateColors.KraftPaperLight -> scheme.background
        CrateColors.StampGreenLight -> semantics.successContainer
        CrateColors.DangerRedLight -> scheme.errorContainer
        CrateColors.TapeAmber -> semantics.accentContainer
        else -> if (requestedColor.alpha < 0.9f && requestedColor != Color.Transparent) {
            scheme.primaryContainer.copy(alpha = 0.52f)
        } else {
            requestedColor
        }
    }
}

/**
 * 四态自适应卡片组件（卡通浅/深、MD3浅/深全自动高对比）。
 *
 * @param modifier 外部布局修饰符。
 * @param containerColor 语义表面色（内部自动适配当前深浅色与主题风格）。
 * @param borderColor 卡通模式描边色（默认取当前语义高对比边框色）。
 * @param shadowColor 卡通模式硬投影色（默认取当前语义投影色）。
 * @param cornerRadius 圆角半径。
 * @param shadowOffset 偏移阴影距离。
 * @param borderWidth 描边线宽。
 * @param onClick 可选点击回调。
 * @param contentPadding 内容内边距。
 * @param content 卡片内部组合内容。
 */
@Composable
fun CartoonCard(
    modifier: Modifier = Modifier,
    containerColor: Color = CrateColors.CreamCard,
    borderColor: Color = Color.Unspecified,
    shadowColor: Color = Color.Unspecified,
    cornerRadius: Dp = 18.dp,
    shadowOffset: Dp = 3.dp,
    borderWidth: Dp = 2.dp,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(14.dp),
    content: @Composable BoxScope.() -> Unit
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val semantics = LocalCrateSemanticColors.current
    val resolvedBg = resolveAdaptiveSurfaceColor(containerColor)

    if (isMd3) {
        if (onClick != null) {
            Card(
                onClick = onClick,
                modifier = modifier,
                shape = Md3CardShape,
                colors = CardDefaults.cardColors(
                    containerColor = resolvedBg,
                    contentColor = MaterialTheme.colorScheme.onSurface
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Box(modifier = Modifier.padding(contentPadding), content = content)
            }
        } else {
            Card(
                modifier = modifier,
                shape = Md3CardShape,
                colors = CardDefaults.cardColors(
                    containerColor = resolvedBg,
                    contentColor = MaterialTheme.colorScheme.onSurface
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Box(modifier = Modifier.padding(contentPadding), content = content)
            }
        }
        return
    }

    val effectiveBorder = if (borderColor == Color.Unspecified || borderColor == CrateColors.InkOutline) {
        semantics.borderColor
    } else {
        borderColor
    }
    val effectiveShadow = if (shadowColor == Color.Unspecified || shadowColor == CrateColors.InkOutline) {
        semantics.shadowColor
    } else {
        shadowColor
    }

    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }

    // 仅可点击卡片才订阅按压状态与位移动画，静态卡片走零动画轻量路径以提升长页面滑动帧率。
    val interactionModifier = if (onClick != null) {
        val reducedMotion = rememberReducedMotionEnabled()
        val interactionSource = remember { MutableInteractionSource() }
        val isPressed by interactionSource.collectIsPressedAsState()
        val animatedOffset by animateDpAsState(
            targetValue = if (isPressed) shadowOffset * 0.65f else 0.dp,
            animationSpec = if (reducedMotion) snap() else spring(dampingRatio = 0.65f, stiffness = 700f),
            label = "cartoonCardOffset"
        )
        Modifier
            .offset(x = animatedOffset, y = animatedOffset)
            .clip(shape)
            .background(resolvedBg, shape)
            .border(BorderStroke(borderWidth, effectiveBorder), shape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
    } else {
        Modifier
            .clip(shape)
            .background(resolvedBg, shape)
            .border(BorderStroke(borderWidth, effectiveBorder), shape)
    }

    // 当阴影偏移为 0 时直接跳过硬投影绘制，进一步降低长列表静态行卡片的绘制开销。
    val shadowModifier = if (shadowOffset > 0.dp) {
        Modifier
            .padding(end = shadowOffset, bottom = shadowOffset)
            .drawBehind {
                val offsetPx = shadowOffset.toPx()
                val radiusPx = cornerRadius.toPx()
                drawRoundRect(
                    color = effectiveShadow,
                    topLeft = Offset(offsetPx, offsetPx),
                    size = size,
                    cornerRadius = CornerRadius(radiusPx, radiusPx)
                )
            }
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .then(shadowModifier)
            .then(interactionModifier)
            .padding(contentPadding)
    ) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
            content()
        }
    }
}

/**
 * 四态自适应主操作按钮（卡通按压硬投影 / MD3 标准按钮）。
 *
 * @param text 按钮主文案。
 * @param onClick 点击事件回调。
 * @param modifier 外部修饰符。
 * @param enabled 是否可点击。
 * @param containerColor 语义背景色。
 * @param contentColor 卡通浅色文字色（深色与 MD3 下自动保持高对比）。
 * @param leadingIcon 可选前置图标。
 * @param shadowOffset 硬投影偏移量。
 */
@Composable
fun CartoonButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = CrateColors.TapeAmber,
    contentColor: Color = Color.Unspecified,
    leadingIcon: ImageVector? = null,
    shadowOffset: Dp = 3.dp
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val reducedMotion = rememberReducedMotionEnabled()
    val colorSpec = MotionTokens.colorSpec(
        durationMillis = MotionTokens.DURATION_STANDARD,
        reducedMotion = reducedMotion
    )

    val isTonal = containerColor == CrateColors.KraftPaperSurface ||
        containerColor == CrateColors.KraftPaperLight ||
        containerColor == CrateColors.KraftPaperDeep
    val isDanger = containerColor == CrateColors.DangerRed

    if (isMd3) {
        val shape = RoundedCornerShape(16.dp)
        if (isTonal) {
            FilledTonalButton(
                onClick = onClick,
                enabled = enabled,
                modifier = modifier,
                shape = shape,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
            ) {
                if (leadingIcon != null) {
                    Icon(imageVector = leadingIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                )
            }
        } else {
            val md3Container by animateColorAsState(
                targetValue = if (isDanger) scheme.error else scheme.primary,
                animationSpec = colorSpec,
                label = "md3ButtonBg"
            )
            val md3Content by animateColorAsState(
                targetValue = if (isDanger) scheme.onError else scheme.onPrimary,
                animationSpec = colorSpec,
                label = "md3ButtonFg"
            )
            Button(
                onClick = onClick,
                enabled = enabled,
                modifier = modifier,
                shape = shape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = md3Container,
                    contentColor = md3Content
                ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
            ) {
                if (leadingIcon != null) {
                    Icon(imageVector = leadingIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                )
            }
        }
        return
    }

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressShift by animateDpAsState(
        targetValue = if (isPressed && enabled) shadowOffset else 0.dp,
        animationSpec = if (reducedMotion) snap() else MotionTokens.TactilePressDpSpring,
        label = "cartoonButtonShift"
    )
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed && enabled) 0.97f else 1f,
        animationSpec = if (reducedMotion) snap() else MotionTokens.TactilePressSpring,
        label = "cartoonButtonScale"
    )
    val cornerRadius = 16.dp
    val shape = RoundedCornerShape(cornerRadius)
    val targetBg = when {
        !enabled -> scheme.surfaceContainerHigh
        isDanger -> scheme.error
        isTonal -> scheme.surfaceContainer
        containerColor == CrateColors.TapeAmber -> semantics.accentContainer
        containerColor == CrateColors.AcrylicMint -> CrateColors.AcrylicMint
        else -> resolveAdaptiveSurfaceColor(containerColor)
    }
    val targetContent = when {
        !enabled -> semantics.mutedText
        isDanger -> scheme.onError
        isTonal -> scheme.onSurface
        containerColor == CrateColors.TapeAmber -> semantics.onAccentContainer
        containerColor == CrateColors.StampGreenLight -> semantics.onSuccessContainer
        containerColor == CrateColors.AcrylicMint -> CrateColors.InkOutline
        contentColor != Color.Unspecified -> contentColor
        else -> scheme.onSurface
    }
    val targetBorderColor = if (enabled) semantics.borderColor else semantics.mutedText
    val targetShadowColor = if (enabled) semantics.shadowColor else semantics.mutedText

    val resolvedBg by animateColorAsState(
        targetValue = targetBg,
        animationSpec = colorSpec,
        label = "cartoonButtonBg"
    )
    val resolvedContent by animateColorAsState(
        targetValue = targetContent,
        animationSpec = colorSpec,
        label = "cartoonButtonFg"
    )
    val borderStrokeColor by animateColorAsState(
        targetValue = targetBorderColor,
        animationSpec = colorSpec,
        label = "cartoonButtonBorder"
    )
    val resolvedShadowColor by animateColorAsState(
        targetValue = targetShadowColor,
        animationSpec = colorSpec,
        label = "cartoonButtonShadow"
    )

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .padding(end = shadowOffset, bottom = shadowOffset)
            .drawBehind {
                val offsetPx = shadowOffset.toPx()
                val radiusPx = cornerRadius.toPx()
                drawRoundRect(
                    color = resolvedShadowColor,
                    topLeft = Offset(offsetPx, offsetPx),
                    size = size,
                    cornerRadius = CornerRadius(radiusPx, radiusPx)
                )
            }
            .offset(x = pressShift, y = pressShift)
            .clip(shape)
            .background(resolvedBg, shape)
            .border(2.dp, borderStrokeColor, shape)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 16.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = resolvedContent,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge.copy(
                    color = resolvedContent,
                    fontWeight = FontWeight.ExtraBold
                )
            )
        }
    }
}

/**
 * 四态自适应标签芯片（自动保证浅色与深色模式高对比度文字与描边）。
 *
 * @param text 标签文本。
 * @param containerColor 语义背景色。
 * @param contentColor 可选前景文字色（默认依据语义背景自动选择高对比前景色）。
 * @param modifier 外部修饰符。
 * @param icon 可选前置图标。
 * @param onClick 可选点击回调。
 */
@Composable
fun CartoonChip(
    text: String,
    containerColor: Color = CrateColors.KraftPaperSurface,
    contentColor: Color = Color.Unspecified,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    onClick: (() -> Unit)? = null
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val shape = if (isMd3) ChipShapeMd3 else ChipShapeCartoon
    val reducedMotion = rememberReducedMotionEnabled()

    val (targetBg, targetFg) = when (containerColor) {
        CrateColors.TapeAmber -> semantics.accentContainer to semantics.onAccentContainer
        CrateColors.StampGreenLight, CrateColors.AcrylicMint -> semantics.successContainer to semantics.onSuccessContainer
        CrateColors.DangerRedLight -> scheme.errorContainer to scheme.onErrorContainer
        CrateColors.KraftPaperSurface, CrateColors.KraftPaperDeep -> scheme.surfaceContainerHigh to scheme.onSurface
        else -> {
            val resolvedBg = resolveAdaptiveSurfaceColor(containerColor)
            // 自定义高亮度不透明底色在深色模式下若仍回退到近白 onSurface 会导致文字失读，按相对亮度兜底深墨色。
            val isBrightOpaqueCustomBg = resolvedBg == containerColor &&
                resolvedBg.alpha >= 0.9f &&
                resolvedBg.luminance() > 0.5f
            val resolvedFg = when {
                isBrightOpaqueCustomBg -> {
                    if (contentColor != Color.Unspecified && contentColor.luminance() < 0.4f) {
                        contentColor
                    } else {
                        CrateColors.InkOutline
                    }
                }
                contentColor != Color.Unspecified &&
                    contentColor != CrateColors.InkOutline &&
                    contentColor != CrateColors.InkSecondary -> contentColor
                else -> scheme.onSurface
            }
            resolvedBg to resolvedFg
        }
    }

    val colorSpec = MotionTokens.colorSpec(
        durationMillis = MotionTokens.DURATION_STANDARD,
        reducedMotion = reducedMotion
    )
    val bg by animateColorAsState(targetValue = targetBg, animationSpec = colorSpec, label = "chipBg")
    val fg by animateColorAsState(targetValue = targetFg, animationSpec = colorSpec, label = "chipFg")
    val borderColor by animateColorAsState(
        targetValue = semantics.borderColor,
        animationSpec = colorSpec,
        label = "chipBorder"
    )

    // 仅可交互标签订阅按压态与缩放弹簧，静态状态徽章保持零按压开销以保护长列表滚动帧率。
    val interactionModifier = if (onClick != null) {
        val interactionSource = remember { MutableInteractionSource() }
        val isPressed by interactionSource.collectIsPressedAsState()
        val pressScale by animateFloatAsState(
            targetValue = if (isPressed) 0.96f else 1f,
            animationSpec = if (reducedMotion) snap() else MotionTokens.TactilePressSpring,
            label = "chipPressScale"
        )
        modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                onClick = onClick
            )
    } else {
        modifier
    }

    Surface(
        modifier = interactionModifier,
        shape = shape,
        color = bg,
        border = if (isMd3) null else BorderStroke(1.5.dp, borderColor)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(13.dp)
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium.copy(
                    color = fg,
                    fontWeight = if (isMd3) FontWeight.SemiBold else FontWeight.Bold
                )
            )
        }
    }
}

/**
 * 紧凑图标胶囊按钮，与 [CartoonChip] 保持一致的圆角、边框与四态主题配色。
 *
 * @param icon 居中展示的矢量图标。
 * @param contentDescription 无障碍语义描述。
 * @param containerColor 语义背景色。
 * @param modifier 外部修饰符。
 * @param onClick 点击回调。
 */
@Composable
fun CartoonIconChip(
    icon: ImageVector,
    contentDescription: String,
    containerColor: Color = CrateColors.KraftPaperSurface,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val shape = if (isMd3) ChipShapeMd3 else ChipShapeCartoon
    val reducedMotion = rememberReducedMotionEnabled()

    val (targetBg, targetFg) = when (containerColor) {
        CrateColors.TapeAmber -> semantics.accentContainer to semantics.onAccentContainer
        CrateColors.StampGreenLight, CrateColors.AcrylicMint -> semantics.successContainer to semantics.onSuccessContainer
        CrateColors.DangerRedLight -> scheme.errorContainer to scheme.onErrorContainer
        else -> scheme.surfaceContainerHigh to scheme.onSurface
    }

    val colorSpec = MotionTokens.colorSpec(
        durationMillis = MotionTokens.DURATION_STANDARD,
        reducedMotion = reducedMotion
    )
    val bg by animateColorAsState(targetValue = targetBg, animationSpec = colorSpec, label = "iconChipBg")
    val fg by animateColorAsState(targetValue = targetFg, animationSpec = colorSpec, label = "iconChipFg")
    val borderColor by animateColorAsState(
        targetValue = semantics.borderColor,
        animationSpec = colorSpec,
        label = "iconChipBorder"
    )
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 0.96f else 1f,
        animationSpec = if (reducedMotion) snap() else MotionTokens.TactilePressSpring,
        label = "iconChipPressScale"
    )

    Surface(
        modifier = modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                onClick = onClick
            ),
        shape = shape,
        color = bg,
        border = if (isMd3) null else BorderStroke(1.5.dp, borderColor)
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = fg,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

/**
 * 顶部紧凑工具栏：左侧可横向滑动的分类/状态胶囊区，右侧固定「筛选」与紧凑「刷新」图标胶囊。
 *
 * 左侧滑动区右端附带与页面背景融合的柔和渐隐遮罩，直观提示可横向滑动，
 * 同时确保高频的「筛选」与「刷新」入口始终固定可见、无需滑动寻找。
 *
 * @param filterLabel 筛选按钮展示文案（例如 `"筛选 大小↓"`）。
 * @param filterHighlighted 筛选按钮是否使用高亮底色（例如开启增量备份或非默认筛选时）。
 * @param onFilterClick 点击「筛选」按钮回调。
 * @param onRefreshClick 点击「刷新」按钮回调。
 * @param modifier 外部修饰符。
 * @param scrollableItems 左侧 `LazyRow` 内部可横向滚动的胶囊项定义。
 */
@Composable
fun StickyFilterToolbar(
    filterLabel: String,
    filterHighlighted: Boolean,
    onFilterClick: () -> Unit,
    onRefreshClick: () -> Unit,
    modifier: Modifier = Modifier,
    scrollableItems: LazyListScope.() -> Unit
) {
    val scheme = MaterialTheme.colorScheme

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart
        ) {
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically,
                contentPadding = PaddingValues(end = 12.dp),
                content = scrollableItems
            )
            // 左侧可滑动条右边缘柔和渐隐，暗示后续仍有可滑动分类按钮。
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(16.dp)
                    .height(28.dp)
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(Color.Transparent, scheme.background)
                        )
                    )
            )
        }

        // 细分隔线，将可滑分类区与右侧固定动作区清晰隔离。
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(18.dp)
                .background(scheme.outlineVariant.copy(alpha = 0.7f))
        )

        CartoonChip(
            text = filterLabel,
            icon = Icons.Rounded.Tune,
            containerColor = if (filterHighlighted) {
                CrateColors.StampGreenLight
            } else {
                CrateColors.KraftPaperSurface
            },
            onClick = onFilterClick
        )

        CartoonIconChip(
            icon = Icons.Rounded.Refresh,
            contentDescription = "刷新列表",
            containerColor = CrateColors.KraftPaperSurface,
            onClick = onRefreshClick
        )
    }
}

/**
 * 面向千级应用与历史归档预览列表的受限并发图标解码器与 256 项 LRU 内存缓存。
 *
 * 通过 `Semaphore(permits = 4)` 限制并发 `PackageManager.getApplicationIcon` 解码数，
 * 严格下采样至 `96×96 px`，并对已卸载/无图标包名提供 128 项负向 LRU 缓存，
 * 避免快速滑动历史备份仓库时反复触发无效 Binder IPC 与显存抖动。
 */
private object AppIconMemoryCache {
    /** 目标图标统一像素边长（96×96 px，兼顾 3x 屏幕清晰度与低显存占用）。 */
    private const val TARGET_ICON_PX = 96

    /** 最多缓存 256 个已解码应用图标位图（峰值显存约 9 MB）。 */
    private val cache = LruCache<String, ImageBitmap>(256)

    /** 负向缓存：记录最近未查到图标的已卸载或虚拟包名，避免滑动时重复 IPC 查询。 */
    private val missingPackages = LruCache<String, Boolean>(128)

    /** 并发图标解码信号量（最多 4 个后台解码协程同时运行）。 */
    private val decodeSemaphore = Semaphore(permits = 4)

    /**
     * 读取缓存中的应用图标。
     *
     * @param packageName 目标应用包名。
     * @return 命中时返回已下采样的 [ImageBitmap]，未命中返回 `null`。
     */
    fun get(packageName: String): ImageBitmap? = synchronized(cache) {
        cache.get(packageName)
    }

    /**
     * 判断指定包名是否已被负向缓存标记为无可用本地图标。
     *
     * @param packageName 目标应用包名。
     * @return 若近期已确认无法从系统加载图标则返回 `true`。
     */
    fun isKnownMissing(packageName: String): Boolean = synchronized(cache) {
        missingPackages.get(packageName) == true
    }

    /**
     * 在受限并发下异步加载、严格下采样至 `96×96 px` 并写入 LRU 缓存。
     *
     * @param context Android 上下文。
     * @param packageName 目标应用包名。
     * @return 成功返回 [ImageBitmap]，失败时写入负向缓存并返回 `null`。
     */
    suspend fun loadOrDecode(context: Context, packageName: String): ImageBitmap? {
        get(packageName)?.let { return it }
        if (isKnownMissing(packageName)) return null
        return withContext(Dispatchers.IO) {
            decodeSemaphore.withPermit {
                get(packageName)?.let { return@withPermit it }
                if (isKnownMissing(packageName)) return@withPermit null
                val decoded = runCatching {
                    val drawable = context.packageManager.getApplicationIcon(packageName)
                    drawableToDownscaledImageBitmap(drawable, TARGET_ICON_PX)
                }.getOrNull()
                synchronized(cache) {
                    if (decoded != null) {
                        missingPackages.remove(packageName)
                        cache.put(packageName, decoded)
                    } else {
                        missingPackages.put(packageName, true)
                    }
                }
                decoded
            }
        }
    }

    /**
     * 将任意尺寸 [Drawable] 严格缩放为 `sizePx × sizePx` 的 [ImageBitmap]。
     *
     * @param drawable 系统返回的应用图标 [Drawable]。
     * @param sizePx 目标像素边长。
     * @return 下采样后的 [ImageBitmap]。
     */
    private fun drawableToDownscaledImageBitmap(drawable: Drawable, sizePx: Int): ImageBitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
            val src = drawable.bitmap
            if (src.width == sizePx && src.height == sizePx) {
                return src.asImageBitmap()
            }
            val scaled = Bitmap.createScaledBitmap(src, sizePx, sizePx, true)
            return scaled.asImageBitmap()
        }
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bitmap.asImageBitmap()
    }
}

/**
 * 异步加载并带 256 项 LRU 缓存、负向缓存与 4 路并发限流的应用图标组件。
 *
 * @param packageName 目标应用包名。
 * @param contentDescription 无障碍描述文本。
 * @param modifier 外部修饰符。
 * @param size 图标显示尺寸。
 * @param fallbackColor 占位背景色。
 */
@Composable
fun AppIconImage(
    packageName: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    fallbackColor: Color = CrateColors.CardboardLight
) {
    val context = LocalContext.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val semantics = LocalCrateSemanticColors.current
    val reducedMotion = rememberReducedMotionEnabled()
    val cachedBitmap = remember(packageName) { AppIconMemoryCache.get(packageName) }
    val hitMemoryCache = cachedBitmap != null
    var iconBitmap by remember(packageName) {
        mutableStateOf(cachedBitmap)
    }

    LaunchedEffect(packageName) {
        if (iconBitmap == null && !AppIconMemoryCache.isKnownMissing(packageName)) {
            iconBitmap = AppIconMemoryCache.loadOrDecode(context, packageName)
        }
    }

    val loaded = iconBitmap
    val placeholderBg = if (isMd3) {
        MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
        fallbackColor.copy(alpha = 0.55f)
    }

    Box(
        modifier = modifier
            .size(size)
            .clip(AppIconShape)
            .then(
                if (isMd3) Modifier else Modifier.border(1.5.dp, semantics.borderColor, AppIconShape)
            ),
        contentAlignment = Alignment.Center
    ) {
        // 命中 LRU 缓存时直接绘制位图并跳过淡入动画，确保千级列表快速滑动零额外开销。
        if (hitMemoryCache && loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = contentDescription,
                modifier = Modifier.size(size)
            )
        } else {
            val iconAlpha by animateFloatAsState(
                targetValue = if (loaded != null) 1f else 0f,
                animationSpec = MotionTokens.floatSpec(
                    durationMillis = MotionTokens.DURATION_FAST,
                    reducedMotion = reducedMotion
                ),
                label = "appIconFadeIn"
            )
            if (iconAlpha < 1f) {
                Box(
                    modifier = Modifier
                        .size(size)
                        .graphicsLayer { alpha = 1f - iconAlpha }
                        .background(placeholderBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Android,
                        contentDescription = if (loaded == null) contentDescription else null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(size * 0.58f)
                    )
                }
            }
            if (loaded != null) {
                Image(
                    bitmap = loaded,
                    contentDescription = contentDescription,
                    modifier = Modifier
                        .size(size)
                        .graphicsLayer { alpha = iconAlpha }
                )
            }
        }
    }
}

/**
 * 密码保护口令输入弹窗（适配四态浅/深色主题）。
 *
 * @param title 弹窗标题。
 * @param subtitle 说明文案。
 * @param confirmLabel 确认按钮文案。
 * @param onDismiss 取消/关闭回调。
 * @param onConfirm 确认输入回调，参数为用户输入的口令。
 */
@Composable
fun PassphraseDialog(
    title: String,
    subtitle: String,
    confirmLabel: String = "确认",
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var passphrase by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val reducedMotion = rememberReducedMotionEnabled()

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(24.dp),
        icon = {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("加密口令") },
                    visualTransformation = if (visible) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { visible = !visible }) {
                            AnimatedContent(
                                targetState = visible,
                                transitionSpec = {
                                    if (reducedMotion) {
                                        EnterTransition.None togetherWith ExitTransition.None
                                    } else {
                                        (scaleIn(
                                            animationSpec = tween(
                                                durationMillis = MotionTokens.DURATION_FAST,
                                                easing = MotionTokens.EmphasizedEasing
                                            ),
                                            initialScale = 0.78f
                                        ) + fadeIn(
                                            tween(
                                                durationMillis = MotionTokens.DURATION_FAST,
                                                easing = MotionTokens.SmoothMd3Easing
                                            )
                                        )) togetherWith (scaleOut(
                                            animationSpec = tween(
                                                durationMillis = MotionTokens.DURATION_FAST,
                                                easing = MotionTokens.SmoothMd3Easing
                                            ),
                                            targetScale = 0.78f
                                        ) + fadeOut(
                                            tween(
                                                durationMillis = MotionTokens.DURATION_FAST,
                                                easing = MotionTokens.SmoothMd3Easing
                                            )
                                        ))
                                    }
                                },
                                label = "passphraseVisibilityIcon"
                            ) { isVisible ->
                                Icon(
                                    imageVector = if (isVisible) {
                                        Icons.Rounded.VisibilityOff
                                    } else {
                                        Icons.Rounded.Visibility
                                    },
                                    contentDescription = if (isVisible) "隐藏口令" else "显示口令"
                                )
                            }
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                        cursorColor = MaterialTheme.colorScheme.primary
                    )
                )
            }
        },
        confirmButton = {
            CartoonButton(
                text = confirmLabel,
                enabled = passphrase.isNotBlank(),
                containerColor = CrateColors.TapeAmber,
                onClick = { onConfirm(passphrase) }
            )
        },
        dismissButton = {
            CartoonButton(
                text = "取消",
                containerColor = CrateColors.KraftPaperSurface,
                onClick = onDismiss
            )
        }
    )
}

/**
 * 将字节数格式化为易读的存储容量字符串（支持 B / KB / MB / GB / TB，绝不发生 Int 溢出）。
 *
 * @param bytes 64 位字节数。
 * @return 格式化后的容量文本（GB/TB 保留两位小数）。
 */
fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    val tb = gb * 1024.0
    val value = bytes.toDouble()
    return when {
        value >= tb -> String.format(Locale.US, "%.2f TB", value / tb)
        value >= gb -> String.format(Locale.US, "%.2f GB", value / gb)
        value >= mb -> String.format(Locale.US, "%.1f MB", value / mb)
        value >= kb -> String.format(Locale.US, "%.0f KB", value / kb)
        else -> "$bytes B"
    }
}

/**
 * 将吞吐速率（字节/秒）格式化为带单位的速率字符串。
 */
fun formatSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "0 MB/s"
    val mb = 1024.0 * 1024.0
    val kb = 1024.0
    val value = bytesPerSec.toDouble()
    return when {
        value >= mb -> String.format(Locale.US, "%.1f MB/s", value / mb)
        value >= kb -> String.format(Locale.US, "%.0f KB/s", value / kb)
        else -> "$bytesPerSec B/s"
    }
}

/**
 * 将毫秒级时间戳格式化为易读的本地日期时间字符串（复用线程局部格式化器，无重组分配开销）。
 *
 * @param epochMs 毫秒级时间戳。
 * @return 例如 `"2026-12-10 12:30"`；非正时间戳返回 `"--"`。
 */
fun formatTimestamp(epochMs: Long): String {
    if (epochMs <= 0L) return "--"
    return TimestampFormatterCache.format(epochMs)
}
