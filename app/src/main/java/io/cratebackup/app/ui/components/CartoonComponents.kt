package io.cratebackup.app.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.cratebackup.app.ui.theme.CrateColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 卡通纸箱风格硬投影卡片。
 *
 * 绘制 2.dp 清晰墨线描边与右下角硬质偏移投影，支持点击时的弹跳按压反馈。
 *
 * @param modifier 外部布局修饰符。
 * @param containerColor 卡片内部底色。
 * @param borderColor 描边墨线颜色。
 * @param shadowColor 偏移硬投影颜色。
 * @param cornerRadius 圆角半径。
 * @param shadowOffset 偏移阴影距离。
 * @param borderWidth 描边线宽。
 * @param onClick 可选点击回调；非空时启用按压弹跳效果。
 * @param contentPadding 内容内边距。
 * @param content 卡片内部组合内容。
 */
@Composable
fun CartoonCard(
    modifier: Modifier = Modifier,
    containerColor: Color = CrateColors.CreamCard,
    borderColor: Color = CrateColors.InkOutline,
    shadowColor: Color = CrateColors.InkOutline,
    cornerRadius: Dp = 18.dp,
    shadowOffset: Dp = 3.dp,
    borderWidth: Dp = 2.dp,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(14.dp),
    content: @Composable BoxScope.() -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val animatedOffset by animateDpAsState(
        targetValue = if (isPressed && onClick != null) shadowOffset * 0.65f else 0.dp,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = 700f),
        label = "cartoonCardOffset"
    )
    val shape = RoundedCornerShape(cornerRadius)

    Box(
        modifier = modifier
            .padding(end = shadowOffset, bottom = shadowOffset)
            .drawBehind {
                val offsetPx = shadowOffset.toPx()
                val radiusPx = cornerRadius.toPx()
                drawRoundRect(
                    color = shadowColor,
                    topLeft = Offset(offsetPx, offsetPx),
                    size = size,
                    cornerRadius = CornerRadius(radiusPx, radiusPx)
                )
            }
            .offset(x = animatedOffset, y = animatedOffset)
            .clip(shape)
            .background(containerColor, shape)
            .border(BorderStroke(borderWidth, borderColor), shape)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onClick
                    )
                } else {
                    Modifier
                }
            )
            .padding(contentPadding),
        content = content
    )
}

/**
 * 卡通触感按压按钮。
 *
 * 按下时按钮实体向右下角压低并贴合墨色硬投影，提供极具手工感的按压反馈。
 *
 * @param text 按钮主文案。
 * @param onClick 点击事件回调。
 * @param modifier 外部修饰符。
 * @param enabled 是否可点击。
 * @param containerColor 按钮背景色。
 * @param contentColor 按钮图标与文字色。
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
    contentColor: Color = CrateColors.InkOutline,
    leadingIcon: ImageVector? = null,
    shadowOffset: Dp = 3.dp
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressShift by animateDpAsState(
        targetValue = if (isPressed && enabled) shadowOffset else 0.dp,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 900f),
        label = "cartoonButtonShift"
    )
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed && enabled) 0.985f else 1f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 900f),
        label = "cartoonButtonScale"
    )
    val cornerRadius = 16.dp
    val shape = RoundedCornerShape(cornerRadius)
    val effectiveBg = if (enabled) containerColor else CrateColors.KraftPaperDeep
    val effectiveContent = if (enabled) contentColor else CrateColors.InkMuted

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
                    color = if (enabled) CrateColors.InkOutline else CrateColors.InkMuted,
                    topLeft = Offset(offsetPx, offsetPx),
                    size = size,
                    cornerRadius = CornerRadius(radiusPx, radiusPx)
                )
            }
            .offset(x = pressShift, y = pressShift)
            .clip(shape)
            .background(effectiveBg, shape)
            .border(2.dp, if (enabled) CrateColors.InkOutline else CrateColors.InkMuted, shape)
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
                    tint = effectiveContent,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge.copy(
                    color = effectiveContent,
                    fontWeight = FontWeight.ExtraBold
                )
            )
        }
    }
}

/**
 * 卡通描边小标签芯片。
 *
 * @param text 标签文本。
 * @param containerColor 背景色。
 * @param contentColor 文字与图标颜色。
 * @param modifier 外部修饰符。
 * @param icon 可选前置图标。
 * @param onClick 可选点击回调。
 */
@Composable
fun CartoonChip(
    text: String,
    containerColor: Color = CrateColors.KraftPaperSurface,
    contentColor: Color = CrateColors.InkOutline,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    onClick: (() -> Unit)? = null
) {
    val shape = RoundedCornerShape(10.dp)
    Surface(
        modifier = modifier
            .clip(shape)
            .then(
                if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier
            ),
        shape = shape,
        color = containerColor,
        border = BorderStroke(1.5.dp, CrateColors.InkOutline)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(13.dp)
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium.copy(
                    color = contentColor,
                    fontWeight = FontWeight.Bold
                )
            )
        }
    }
}

/**
 * 应用图标内存 LRU 缓存，避免列表滚动时重复从 PackageManager 解码导致掉帧。
 */
private object AppIconMemoryCache {
    /** 最多缓存 120 个应用图标位图。 */
    private val cache = LruCache<String, ImageBitmap>(120)

    /**
     * 读取缓存中的应用图标。
     *
     * @param packageName 应用包名。
     * @return 命中的位图，未命中返回 null。
     */
    fun get(packageName: String): ImageBitmap? = synchronized(cache) {
        cache.get(packageName)
    }

    /**
     * 写入应用图标到缓存。
     *
     * @param packageName 应用包名。
     * @param bitmap 已解码的位图。
     */
    fun put(packageName: String, bitmap: ImageBitmap) {
        synchronized(cache) {
            cache.put(packageName, bitmap)
        }
    }
}

/**
 * 将 Android [Drawable] 安全转换为指定尺寸的 [ImageBitmap]。
 *
 * @param drawable 源图标 Drawable。
 * @param sizePx 目标正方形像素边长。
 * @return 转换后的 [ImageBitmap]。
 */
private fun drawableToImageBitmap(drawable: Drawable, sizePx: Int = 96): ImageBitmap {
    if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
        val src = drawable.bitmap
        if (src.width <= sizePx * 2 && src.height <= sizePx * 2) {
            return src.asImageBitmap()
        }
    }
    val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    drawable.setBounds(0, 0, sizePx, sizePx)
    drawable.draw(canvas)
    return bitmap.asImageBitmap()
}

/**
 * 在 IO 线程安全加载应用图标并写入 LRU 缓存。
 *
 * @param context Android 上下文。
 * @param packageName 应用包名。
 * @return 成功返回 [ImageBitmap]，包不存在或加载异常返回 null。
 */
private suspend fun loadAppIconBitmap(context: Context, packageName: String): ImageBitmap? {
    AppIconMemoryCache.get(packageName)?.let { return it }
    return withContext(Dispatchers.IO) {
        runCatching {
            val drawable = context.packageManager.getApplicationIcon(packageName)
            drawableToImageBitmap(drawable).also { bitmap ->
                AppIconMemoryCache.put(packageName, bitmap)
            }
        }.getOrNull()
    }
}

/**
 * 异步加载并带缓存的应用图标组件。
 *
 * 加载中或包名不可解析时展示卡通风格 Android 占位图标，避免主线程阻塞。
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
    var iconBitmap by remember(packageName) {
        mutableStateOf(AppIconMemoryCache.get(packageName))
    }

    LaunchedEffect(packageName) {
        if (iconBitmap == null) {
            iconBitmap = loadAppIconBitmap(context, packageName)
        }
    }

    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(if (iconBitmap == null) fallbackColor else Color.Transparent)
            .border(1.5.dp, CrateColors.InkOutline, shape),
        contentAlignment = Alignment.Center
    ) {
        val loaded = iconBitmap
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = contentDescription,
                modifier = Modifier
                    .size(size)
                    .clip(shape)
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.Android,
                contentDescription = contentDescription,
                tint = CrateColors.InkOutline,
                modifier = Modifier.size(size * 0.58f)
            )
        }
    }
}

/**
 * ChaCha20-Poly1305 加密口令输入弹窗。
 *
 * 用于打包备份未配置默认口令或恢复/校验加密归档时向用户安全收集口令；
 * 绝不将口令写入日志。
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

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CrateColors.CreamCard,
        shape = RoundedCornerShape(22.dp),
        icon = {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = CrateColors.CardboardDark
            )
        },
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium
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
                            Icon(
                                imageVector = if (visible) {
                                    Icons.Rounded.VisibilityOff
                                } else {
                                    Icons.Rounded.Visibility
                                },
                                contentDescription = if (visible) "隐藏口令" else "显示口令"
                            )
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = CrateColors.InkOutline,
                        unfocusedBorderColor = CrateColors.CardboardDark,
                        cursorColor = CrateColors.InkOutline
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
 * 将字节数格式化为易读的存储容量字符串（B / KB / MB / GB）。
 *
 * @param bytes 字节数。
 * @return 格式化后的容量字符串。
 */
fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}

/**
 * 将吞吐速率（字节/秒）格式化为带单位的速率字符串。
 *
 * @param bytesPerSec 每秒处理字节数。
 * @return 格式化后的速率文本。
 */
fun formatSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "0 MB/s"
    val mb = 1024.0 * 1024.0
    val kb = 1024.0
    return when {
        bytesPerSec >= mb -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / mb)
        bytesPerSec >= kb -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / kb)
        else -> "$bytesPerSec B/s"
    }
}

/**
 * 将毫秒级时间戳格式化为易读的本地日期时间字符串。
 *
 * @param epochMs UTC 毫秒时间戳。
 * @return `yyyy-MM-dd HH:mm` 格式字符串。
 */
fun formatTimestamp(epochMs: Long): String {
    if (epochMs <= 0L) return "--"
    val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    return formatter.format(Date(epochMs))
}
