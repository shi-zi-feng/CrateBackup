package io.cratebackup.app.ui.animation

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 2.5D 等距纸箱工坊风格的局域网高速传输与设备雷达动效舞台（60/120fps 连续物理驱动）。
 *
 * 与备份/恢复的 [BackupStageCanvas] 保持统一视觉语言：
 * - **缓存工坊背景**：`drawWithCache` 预缓存墙面/地面渐变、细网格、顶部工业桁架与暗角，全面适配四态主题；
 * - **双轨连续光流**：主抛物线上 10 枚 2.5D 亚克力发光体素块携彗星尾迹连续飞渡，下弧回流翠绿 `BLAKE3` 校验脉冲；
 * - **速率平滑插值**：流动角速度随真实 `speedBytesPerSec` 平滑过渡，跨文件切换不卡顿、不重置；
 * - **等距端点箱体反馈**：左右两侧 2.5D 卡通纸箱具备顶/前/侧三面明暗与胶带细节，并随发包/收包呈现柔和呼吸与弹性挤压；
 * - **建立连接态（`isConnecting = true`）**：双箱柔和靠拢呼吸，握手光束与菱形信号点双向汇合；
 * - **自动重连桥梁态（`isReconnecting = true`）**：双箱间绘制琥珀色脉冲修复光波并展示重连进度；
 * - **雷达扫描态**：中央 2.5D 纸箱置于旋转扫描圆盘之上，4 圈脉冲声呐与扫描扇面持续扩散；
 * - **等宽防抖速率胶囊**：使用 `tnum` 等宽数字与最小固定宽度，配合上层 650ms 节流杜绝速率数字晃动。
 *
 * @param isScanning 是否正在搜索附近局域网设备。
 * @param isConnecting 是否正在与对端建立 TCP / `CBL2` 握手连接。
 * @param isTransferring 是否正在执行文件发送、接收或上传下载。
 * @param isReceiving 传输方向是否为接收/下载（`true` 表示数据从右向左飞回本机）。
 * @param isFtpMode 是否为云端/FTP 远程模式（决定右侧终点样式与标签）。
 * @param isReconnecting 发送中途断开后是否正在自动重连并断点续传。
 * @param reconnectAttempt 当前自动重连次数。
 * @param maxReconnectAttempts 允许的最大自动重连次数。
 * @param peerLabel 右侧终点标签（例如已固定的对端设备名称）。
 * @param progressFraction 当前总进度（`0f..1f`），用于在轨道下方绘制连续能量底线。
 * @param speedBytesPerSec 经平滑节流后的展示速率（字节/秒）。
 * @param modifier 外部布局修饰符。
 */
@Composable
fun TransferBeamCanvas(
    isScanning: Boolean,
    isTransferring: Boolean,
    isConnecting: Boolean = false,
    isReceiving: Boolean = false,
    isFtpMode: Boolean = false,
    isReconnecting: Boolean = false,
    reconnectAttempt: Int = 0,
    maxReconnectAttempts: Int = 5,
    peerLabel: String = "",
    progressFraction: Float = 0f,
    speedBytesPerSec: Long = 0L,
    modifier: Modifier = Modifier
) {
    val isActive = isScanning || isConnecting || isTransferring || isReconnecting
    val isRadarMode = isScanning && !isTransferring && !isConnecting && !isReconnecting
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val reducedMotion = rememberReducedMotionEnabled()

    // 雷达态与传输态使用连续权重交叉淡入淡出，避免两套 2.5D 舞台硬切闪断。
    val radarBlend by animateFloatAsState(
        targetValue = if (isRadarMode) 1f else 0f,
        animationSpec = MotionTokens.floatSpec(MotionTokens.DURATION_EMPHASIZED, reducedMotion),
        label = "transferRadarBlend"
    )
    val transferBlend = 1f - radarBlend
    val fadeLayerPaint = remember { Paint() }

    // 通过 rememberUpdatedState 读取高频变化属性，杜绝进度刷新取消重建 withFrameNanos 造成跳帧。
    val latestSpeed by rememberUpdatedState(speedBytesPerSec)
    val latestConnecting by rememberUpdatedState(isConnecting)
    val latestTransferring by rememberUpdatedState(isTransferring)
    val latestReconnecting by rememberUpdatedState(isReconnecting)

    var clockSec by remember { mutableFloatStateOf(0f) }
    var flowPhase by remember { mutableFloatStateOf(0f) }
    var smoothedFlowSpeed by remember { mutableFloatStateOf(0.55f) }

    LaunchedEffect(isActive, reducedMotion) {
        if (!isActive || reducedMotion) return@LaunchedEffect
        var lastNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastNanos != 0L) {
                    val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    clockSec += dt
                    val mbps = latestSpeed / (1024f * 1024f)
                    val targetFlow = when {
                        latestReconnecting -> 0.25f
                        latestConnecting -> 0.68f
                        latestTransferring -> (0.55f + (mbps / 75f).coerceIn(0f, 1.15f))
                        else -> 0.35f
                    }
                    // 平滑低通插值，保证速率波动或文件交接时动画连续无突变。
                    smoothedFlowSpeed += (targetFlow - smoothedFlowSpeed) * (dt * 3.8f).coerceAtMost(1f)
                    flowPhase = (flowPhase + dt * smoothedFlowSpeed) % 1000f
                }
                lastNanos = frameNanos
            }
        }
    }

    val shape = RoundedCornerShape(20.dp)
    val primaryColor = scheme.primary
    val borderColor = if (isMd3) scheme.outlineVariant else semantics.borderColor
    val wallTop = scheme.surfaceContainerLowest
    val wallBottom = scheme.surfaceContainerLow
    val floorBottom = scheme.surfaceContainer
    val gridColor = scheme.onSurface.copy(alpha = if (isMd3) 0.035f else 0.055f)
    val horizonColor = borderColor.copy(alpha = if (isMd3) 0.28f else 0.42f)
    val beamColor = scheme.primary.copy(alpha = 0.09f)
    val vignetteColor = scheme.scrim.copy(alpha = if (isMd3) 0.05f else 0.08f)
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(12f, 9f), 0f) }

    Box(
        modifier = modifier
            .clip(shape)
            .border(if (isMd3) 1.dp else 2.dp, borderColor, shape)
            .transferWorkshopBackdrop(
                wallTop = wallTop,
                wallBottom = wallBottom,
                floorBottom = floorBottom,
                gridColor = gridColor,
                horizonColor = horizonColor,
                beamColor = beamColor,
                vignetteColor = vignetteColor
            )
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // 仅在交叉混合过渡期内启用离屏图层透明混合，稳态时零额外合成开销。
            val canvasBounds = Rect(Offset.Zero, size)
            if (radarBlend > 0.005f) {
                val radarScale = 0.95f + 0.05f * radarBlend
                withTransform({
                    scale(scaleX = radarScale, scaleY = radarScale, pivot = center)
                }) {
                    if (radarBlend < 0.995f) {
                        fadeLayerPaint.alpha = radarBlend
                        drawContext.canvas.saveLayer(canvasBounds, fadeLayerPaint)
                    }
                    drawWorkshopRadarStage(
                        elapsedSec = clockSec,
                        primaryColor = primaryColor,
                        outlineColor = borderColor,
                        accentColor = semantics.accentContainer
                    )
                    if (radarBlend < 0.995f) {
                        drawContext.canvas.restore()
                    }
                }
            }
            if (transferBlend > 0.005f) {
                val transferScale = 0.95f + 0.05f * transferBlend
                withTransform({
                    scale(scaleX = transferScale, scaleY = transferScale, pivot = center)
                }) {
                    if (transferBlend < 0.995f) {
                        fadeLayerPaint.alpha = transferBlend
                        drawContext.canvas.saveLayer(canvasBounds, fadeLayerPaint)
                    }
                    drawWorkshopTransferStage(
                        elapsedSec = clockSec,
                        flowPhase = flowPhase,
                        isConnecting = isConnecting,
                        isTransferring = isTransferring,
                        isReceiving = isReceiving,
                        isReconnecting = isReconnecting,
                        isFtpMode = isFtpMode,
                        progressFraction = progressFraction.coerceIn(0f, 1f),
                        primaryColor = primaryColor,
                        successColor = semantics.onSuccessContainer,
                        warningColor = CrateColors.TapeAmber,
                        outlineColor = borderColor,
                        dashEffect = dashEffect
                    )
                    if (transferBlend < 0.995f) {
                        drawContext.canvas.restore()
                    }
                }
            }
        }

        // 顶部居中状态与稳定等宽速率胶囊（退场期保留末次文案与配色以平滑缩放淡出）。
        val topBadgeText = when {
            isReconnecting -> "正在自动重连 (${reconnectAttempt.coerceAtLeast(1)}/$maxReconnectAttempts)..."
            isConnecting -> "正在建立直连通道..."
            isTransferring && speedBytesPerSec > 0L -> formatSteadySpeed(speedBytesPerSec)
            isTransferring -> "通道已就绪..."
            isScanning -> "雷达扫描附近设备中..."
            else -> null
        }
        val targetBadgeBg = when {
            isReconnecting -> CrateColors.TapeAmber
            isConnecting -> CrateColors.AcrylicCyan.copy(alpha = 0.38f)
            isTransferring -> semantics.accentContainer
            isScanning -> scheme.secondaryContainer
            else -> null
        }
        val targetBadgeFg = when {
            isReconnecting -> CrateColors.InkOutline
            isConnecting -> scheme.onSurface
            isTransferring -> semantics.onAccentContainer
            isScanning -> scheme.onSecondaryContainer
            else -> null
        }
        val targetBadgeDot = when {
            isReconnecting -> CrateColors.DangerRed
            isConnecting -> primaryColor
            isTransferring -> semantics.onSuccessContainer
            isScanning -> primaryColor
            else -> null
        }

        var retainedBadgeText by remember { mutableStateOf("") }
        var retainedBadgeBg by remember { mutableStateOf(scheme.secondaryContainer) }
        var retainedBadgeFg by remember { mutableStateOf(scheme.onSecondaryContainer) }
        var retainedBadgeDot by remember { mutableStateOf(primaryColor) }
        LaunchedEffect(topBadgeText, targetBadgeBg, targetBadgeFg, targetBadgeDot) {
            if (topBadgeText != null) {
                retainedBadgeText = topBadgeText
            }
            if (targetBadgeBg != null) {
                retainedBadgeBg = targetBadgeBg
            }
            if (targetBadgeFg != null) {
                retainedBadgeFg = targetBadgeFg
            }
            if (targetBadgeDot != null) {
                retainedBadgeDot = targetBadgeDot
            }
        }

        val animatedBadgeBg by animateColorAsState(
            targetValue = targetBadgeBg ?: retainedBadgeBg,
            animationSpec = MotionTokens.colorSpec(MotionTokens.DURATION_STANDARD, reducedMotion),
            label = "transferBadgeBg"
        )
        val animatedBadgeFg by animateColorAsState(
            targetValue = targetBadgeFg ?: retainedBadgeFg,
            animationSpec = MotionTokens.colorSpec(MotionTokens.DURATION_STANDARD, reducedMotion),
            label = "transferBadgeFg"
        )
        val animatedBadgeDot by animateColorAsState(
            targetValue = targetBadgeDot ?: retainedBadgeDot,
            animationSpec = MotionTokens.colorSpec(MotionTokens.DURATION_STANDARD, reducedMotion),
            label = "transferBadgeDot"
        )

        AnimatedVisibility(
            visible = topBadgeText != null,
            enter = MotionTokens.badgePopEnter(reducedMotion),
            exit = MotionTokens.badgePopExit(reducedMotion),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 10.dp)
        ) {
            Row(
                modifier = Modifier
                    .widthIn(min = if (isTransferring && speedBytesPerSec > 0L) 116.dp else 0.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(animatedBadgeBg)
                    .border(
                        if (isMd3) 0.5.dp else 1.5.dp,
                        borderColor.copy(alpha = 0.7f),
                        RoundedCornerShape(12.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(animatedBadgeDot)
                )
                AnimatedContent(
                    targetState = topBadgeText ?: retainedBadgeText,
                    transitionSpec = {
                        MotionTokens.metricTickerSpec(forward = true, reducedMotion = reducedMotion)
                    },
                    label = "transferBadgeText"
                ) { badgeLabel ->
                    Text(
                        text = badgeLabel,
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = animatedBadgeFg,
                            fontWeight = FontWeight.ExtraBold,
                            fontFeatureSettings = "tnum"
                        ),
                        textAlign = TextAlign.Center,
                        maxLines = 1
                    )
                }
            }
        }

        // 左右端点设备名标签（与传输舞台淡入淡出同步，避免切离雷达态时硬切闪烁）。
        val labelEnter = if (reducedMotion) {
            EnterTransition.None
        } else {
            fadeIn(tween(MotionTokens.DURATION_STANDARD, easing = MotionTokens.SmoothMd3Easing))
        }
        val labelExit = if (reducedMotion) {
            ExitTransition.None
        } else {
            fadeOut(tween(MotionTokens.DURATION_FAST, easing = MotionTokens.SmoothMd3Easing))
        }
        AnimatedVisibility(
            visible = !isRadarMode,
            enter = labelEnter,
            exit = labelExit,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 16.dp, bottom = 9.dp)
        ) {
            Text(
                text = "本机工坊",
                style = MaterialTheme.typography.labelSmall.copy(
                    color = scheme.onSurfaceVariant,
                    fontWeight = FontWeight.ExtraBold
                )
            )
        }
        AnimatedVisibility(
            visible = !isRadarMode,
            enter = labelEnter,
            exit = labelExit,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 9.dp)
        ) {
            Text(
                text = when {
                    isFtpMode -> "远程云仓"
                    peerLabel.isNotBlank() -> peerLabel
                    else -> "目标设备"
                },
                style = MaterialTheme.typography.labelSmall.copy(
                    color = scheme.onSurfaceVariant,
                    fontWeight = FontWeight.ExtraBold
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * 预缓存与 [BackupStageCanvas] 同款的 2.5D 工坊背景层，避免逐帧分配渐变与网格路径。
 */
private fun Modifier.transferWorkshopBackdrop(
    wallTop: Color,
    wallBottom: Color,
    floorBottom: Color,
    gridColor: Color,
    horizonColor: Color,
    beamColor: Color,
    vignetteColor: Color
): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val horizonY = h * 0.66f

    val wallBrush = Brush.verticalGradient(
        colors = listOf(wallTop, wallBottom),
        startY = 0f,
        endY = horizonY
    )
    val floorBrush = Brush.verticalGradient(
        colors = listOf(wallBottom, floorBottom),
        startY = horizonY,
        endY = h
    )
    val gridPath = Path().apply {
        val step = 28f
        var x = step
        while (x < w) {
            moveTo(x, 0f)
            lineTo(x, h)
            x += step
        }
        var y = step
        while (y < h) {
            moveTo(0f, y)
            lineTo(w, y)
            y += step
        }
    }
    val trussY = h * 0.10f
    val trussPath = Path().apply {
        moveTo(0f, trussY)
        lineTo(w, trussY)
        var bx = 22f
        while (bx < w) {
            moveTo(bx, 0f)
            lineTo(bx + 14f, trussY)
            bx += 48f
        }
    }
    val vignetteBrush = Brush.radialGradient(
        colors = listOf(Color.Transparent, vignetteColor),
        center = Offset(w * 0.5f, h * 0.48f),
        radius = max(w, h) * 0.78f
    )

    onDrawBehind {
        drawRect(brush = wallBrush, topLeft = Offset.Zero, size = Size(w, horizonY))
        drawRect(brush = floorBrush, topLeft = Offset(0f, horizonY), size = Size(w, h - horizonY))
        drawPath(path = gridPath, color = gridColor, style = Stroke(width = 1f))
        drawPath(path = trussPath, color = beamColor, style = Stroke(width = 1.5f))
        drawLine(
            color = horizonColor,
            start = Offset(0f, horizonY),
            end = Offset(w, horizonY),
            strokeWidth = 1.5f
        )
        drawRect(brush = vignetteBrush)
    }
}

/**
 * 绘制雷达扫描态：中央 2.5D 等距工坊箱、4 圈脉冲声呐波纹、旋转扫描扇面与闪烁候选信号点。
 */
private fun DrawScope.drawWorkshopRadarStage(
    elapsedSec: Float,
    primaryColor: Color,
    outlineColor: Color,
    accentColor: Color
) {
    val center = Offset(size.width * 0.5f, size.height * 0.58f)
    val maxRx = min(size.width * 0.42f, 240f)
    val maxRy = min(size.height * 0.34f, 68f)

    // 4 圈透视椭圆声呐波纹，营造 2.5D 地面雷达纵深。
    for (i in 0 until 4) {
        val phase = ((elapsedSec * 0.55f) + i / 4f) % 1f
        val rx = 24f + phase * maxRx
        val ry = 10f + phase * maxRy
        val alpha = (1f - phase) * 0.52f
        drawOval(
            color = primaryColor.copy(alpha = alpha),
            topLeft = Offset(center.x - rx, center.y - ry),
            size = Size(rx * 2f, ry * 2f),
            style = Stroke(width = 2.4f)
        )
    }

    // 旋转扫描光束指针。
    val angle = elapsedSec * 1.9f
    val tip = Offset(
        x = center.x + cos(angle) * maxRx * 0.9f,
        y = center.y + sin(angle) * maxRy * 0.9f
    )
    drawLine(
        color = primaryColor.copy(alpha = 0.55f),
        start = center,
        end = tip,
        strokeWidth = 3f,
        cap = StrokeCap.Round
    )
    drawCircle(color = accentColor, radius = 5.5f, center = tip)

    // 两个轻微呼吸的远端信号微光点。
    for (b in 0 until 2) {
        val bAngle = 0.8f + b * 2.7f
        val pulse = 0.35f + 0.65f * ((sin(elapsedSec * 3.1f + b * 1.8f) + 1f) * 0.5f)
        val bx = center.x + cos(bAngle) * maxRx * 0.62f
        val by = center.y + sin(bAngle) * maxRy * 0.56f
        drawCircle(color = CrateColors.StampGreen.copy(alpha = pulse * 0.32f), radius = 12f, center = Offset(bx, by))
        drawCircle(color = CrateColors.StampGreen.copy(alpha = pulse), radius = 4.5f, center = Offset(bx, by))
    }

    val bob = sin(elapsedSec * 2.8f) * 3.2f
    drawIsometricCrate(
        baseCenter = Offset(center.x, center.y + 8f + bob),
        halfW = 24f,
        depthH = 11f,
        boxH = 22f,
        topColor = CrateColors.CardboardLight,
        frontColor = CrateColors.CardboardMid,
        sideColor = CrateColors.CardboardDark,
        tapeColor = CrateColors.TapeAmber,
        outlineColor = outlineColor,
        lidOpenRatio = 0.35f + 0.15f * sin(elapsedSec * 3.2f)
    )
}

/**
 * 绘制双端 2.5D 等距工坊箱之间的连续高速光流与双向 `BLAKE3` 校验脉冲。
 */
private fun DrawScope.drawWorkshopTransferStage(
    elapsedSec: Float,
    flowPhase: Float,
    isConnecting: Boolean,
    isTransferring: Boolean,
    isReceiving: Boolean,
    isReconnecting: Boolean,
    isFtpMode: Boolean,
    progressFraction: Float,
    primaryColor: Color,
    successColor: Color,
    warningColor: Color,
    outlineColor: Color,
    dashEffect: PathEffect
) {
    val w = size.width
    val h = size.height
    val baseLineY = h * 0.72f
    val leftBase = Offset(w * 0.15f, baseLineY)
    val rightBase = Offset(w * 0.85f, baseLineY)

    val leftMouth = Offset(leftBase.x + 12f, leftBase.y - 30f)
    val rightMouth = Offset(rightBase.x - 12f, rightBase.y - 30f)
    val upperCtrl = Offset(w * 0.50f, h * 0.08f)
    val lowerCtrl = Offset(w * 0.50f, h * 0.86f)

    // 地面连续传送进度轨道。
    val trackStart = Offset(leftBase.x + 28f, baseLineY - 2f)
    val trackEnd = Offset(rightBase.x - 28f, baseLineY - 2f)
    drawLine(
        color = outlineColor.copy(alpha = 0.18f),
        start = trackStart,
        end = trackEnd,
        strokeWidth = 6f,
        cap = StrokeCap.Round
    )
    if (isConnecting && !isReconnecting) {
        // 连接握手态：轨道上左右双向流动的高亮扫光条。
        val wave = (sin(elapsedSec * 3.6f) + 1f) * 0.5f
        val segLen = (trackEnd.x - trackStart.x) * 0.28f
        val segStartX = trackStart.x + ((trackEnd.x - trackStart.x) - segLen) * wave
        drawLine(
            color = CrateColors.AcrylicCyan,
            start = Offset(segStartX, trackStart.y),
            end = Offset(segStartX + segLen, trackStart.y),
            strokeWidth = 6f,
            cap = StrokeCap.Round
        )
    } else if (progressFraction > 0f && (isTransferring || isReconnecting)) {
        val fillEnd = Offset(
            x = trackStart.x + (trackEnd.x - trackStart.x) * progressFraction,
            y = trackStart.y
        )
        drawLine(
            color = if (isReconnecting) warningColor else primaryColor,
            start = trackStart,
            end = fillEnd,
            strokeWidth = 6f,
            cap = StrokeCap.Round
        )
    }

    // 主传输抛物线光轨（虚线持续流动感）。
    val arcColor = when {
        isReconnecting -> warningColor
        isConnecting -> CrateColors.AcrylicCyan
        isTransferring -> primaryColor
        else -> primaryColor.copy(alpha = 0.35f)
    }
    drawQuadraticCurveSegments(
        p0 = leftMouth,
        ctrl = upperCtrl,
        p2 = rightMouth,
        color = arcColor.copy(alpha = if (isTransferring || isConnecting || isReconnecting) 0.50f else 0.22f),
        strokeWidth = if (isTransferring || isConnecting) 3.4f else 2.4f,
        dashEffect = dashEffect
    )

    // 下方回流 ACK 引导线（仅活跃传输时点亮）。
    if (isTransferring && !isReconnecting && !isConnecting) {
        drawQuadraticCurveSegments(
            p0 = rightMouth,
            ctrl = lowerCtrl,
            p2 = leftMouth,
            color = successColor.copy(alpha = 0.26f),
            strokeWidth = 2f,
            dashEffect = dashEffect
        )
    }

    val p0 = if (isReceiving) rightMouth else leftMouth
    val p2 = if (isReceiving) leftMouth else rightMouth

    // 自动重连态：双箱之间流动琥珀色脉冲桥接节点，表达正在修复断点并准备续传。
    if (isReconnecting) {
        for (i in 0 until 6) {
            val t = ((flowPhase * 1.4f) + i / 6f) % 1f
            val pt = IsometricMath.evalQuadraticBezier(p0, upperCtrl, p2, t)
            val pulse = 0.45f + 0.55f * sin(t * PI.toFloat())
            drawCircle(color = warningColor.copy(alpha = pulse * 0.32f), radius = 14f, center = pt)
            drawCircle(color = warningColor.copy(alpha = pulse), radius = 5.5f, center = pt)
        }
    } else if (isConnecting) {
        // 专属连接握手动画：左右双向发射青色信号脉冲在弧顶交汇并扩散光环。
        val meet = IsometricMath.evalQuadraticBezier(leftMouth, upperCtrl, rightMouth, 0.5f)
        val ringPhase = (elapsedSec * 1.1f) % 1f
        drawCircle(
            color = CrateColors.AcrylicCyan.copy(alpha = (1f - ringPhase) * 0.55f),
            radius = 8f + ringPhase * 28f,
            center = meet,
            style = Stroke(width = 2.6f)
        )
        for (i in 0 until 3) {
            val t = ((elapsedSec * 0.95f) + i / 3f) % 1f
            val halfT = t * 0.5f
            val leftPulse = IsometricMath.evalQuadraticBezier(leftMouth, upperCtrl, rightMouth, halfT)
            val rightPulse = IsometricMath.evalQuadraticBezier(leftMouth, upperCtrl, rightMouth, 1f - halfT)
            val glowAlpha = 0.35f + 0.65f * sin(t * PI.toFloat())
            drawCircle(color = CrateColors.AcrylicCyan.copy(alpha = glowAlpha * 0.35f), radius = 11f, center = leftPulse)
            drawCircle(color = primaryColor.copy(alpha = glowAlpha), radius = 4.6f, center = leftPulse)
            drawCircle(color = CrateColors.AcrylicCyan.copy(alpha = glowAlpha * 0.35f), radius = 11f, center = rightPulse)
            drawCircle(color = warningColor.copy(alpha = glowAlpha), radius = 4.6f, center = rightPulse)
        }
    } else if (isTransferring) {
        // 高速传输态：10 枚发光 2.5D 亚克力体素块携彗星尾迹飞渡。
        val palette = AcrylicVoxelCubeState.DEFAULT_PALETTE
        val packetCount = 10
        for (i in 0 until packetCount) {
            val t = (flowPhase + i / packetCount.toFloat()) % 1f
            val pos = IsometricMath.evalQuadraticBezier(p0, upperCtrl, p2, t)
            val cubeColor = palette[i % palette.size]
            val scale = 0.80f + 0.32f * sin(t * PI.toFloat())
            val sizePx = 10.5f * scale

            // 彗星拖尾（3 段衰减光晕）。
            for (tail in 1..3) {
                val tailT = (t - tail * 0.028f).coerceAtLeast(0f)
                val tailPos = IsometricMath.evalQuadraticBezier(p0, upperCtrl, p2, tailT)
                drawCircle(
                    color = cubeColor.copy(alpha = 0.24f / tail),
                    radius = sizePx * (1.0f - tail * 0.18f),
                    center = tailPos
                )
            }

            // 柔和外发光。
            drawCircle(
                color = cubeColor.copy(alpha = 0.22f),
                radius = sizePx * 1.55f,
                center = pos
            )

            // 2.5D 迷你亚克力体素立方块（带顶部高光与描边）。
            drawMiniVoxelCube(
                center = pos,
                radius = sizePx * 0.78f,
                baseColor = cubeColor,
                outlineColor = outlineColor.copy(alpha = 0.85f)
            )
        }

        // 下弧 4 枚翠绿色 ACK 回执火花，象征 `CBL2` 分片 BLAKE3 校验确认。
        for (k in 0 until 4) {
            val ackT = ((flowPhase * 1.15f) + k / 4f) % 1f
            val ackPos = IsometricMath.evalQuadraticBezier(p2, lowerCtrl, p0, ackT)
            val alpha = 0.35f + 0.65f * sin(ackT * PI.toFloat())
            drawCircle(color = successColor.copy(alpha = alpha * 0.30f), radius = 8.5f, center = ackPos)
            drawCircle(color = successColor.copy(alpha = alpha), radius = 3.2f, center = ackPos)
        }
    }

    // 计算箱体呼吸与发包/收包弹性伸缩量。
    val sendRecoil = if (isTransferring && !isReconnecting) sin(flowPhase * PI.toFloat() * 4f) * 2.2f else sin(elapsedSec * 2.2f) * 1.2f
    val recvRecoil = if (isTransferring && !isReconnecting) -sin(flowPhase * PI.toFloat() * 4f) * 2.2f else -sin(elapsedSec * 2.2f) * 1.2f
    val leftBob = if (isReceiving) recvRecoil else sendRecoil
    val rightBob = if (isReceiving) sendRecoil else recvRecoil
    val lidPulse = if (isTransferring && !isReconnecting) 0.55f + 0.16f * sin(flowPhase * PI.toFloat() * 4f) else 0.25f

    // 左端：本机 2.5D 卡通纸箱。
    drawIsometricCrate(
        baseCenter = Offset(leftBase.x, leftBase.y + leftBob),
        halfW = 24f,
        depthH = 11f,
        boxH = 26f,
        topColor = CrateColors.CardboardLight,
        frontColor = CrateColors.CardboardMid,
        sideColor = CrateColors.CardboardDark,
        tapeColor = CrateColors.TapeAmber,
        outlineColor = outlineColor,
        lidOpenRatio = lidPulse
    )

    // 右端：目标设备箱或远程云仓箱。
    drawIsometricCrate(
        baseCenter = Offset(rightBase.x, rightBase.y + rightBob),
        halfW = 24f,
        depthH = 11f,
        boxH = 26f,
        topColor = if (isFtpMode) CrateColors.AcrylicCyan.copy(alpha = 0.85f) else CrateColors.CardboardLight,
        frontColor = if (isFtpMode) CrateColors.AcrylicCyan.copy(alpha = 0.60f) else CrateColors.CardboardMid,
        sideColor = if (isFtpMode) primaryColor.copy(alpha = 0.55f) else CrateColors.CardboardDark,
        tapeColor = if (isFtpMode) CrateColors.StampGreen else CrateColors.TapeAmber,
        outlineColor = outlineColor,
        lidOpenRatio = lidPulse
    )
}

/**
 * 以折线段绘制二次贝塞尔光轨（无每帧大 Path 分配）。
 */
private fun DrawScope.drawQuadraticCurveSegments(
    p0: Offset,
    ctrl: Offset,
    p2: Offset,
    color: Color,
    strokeWidth: Float,
    dashEffect: PathEffect
) {
    val steps = 20
    var prev = p0
    for (s in 1..steps) {
        val t = s / steps.toFloat()
        val pt = IsometricMath.evalQuadraticBezier(p0, ctrl, p2, t)
        drawLine(
            color = color,
            start = prev,
            end = pt,
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round,
            pathEffect = dashEffect
        )
        prev = pt
    }
}

/**
 * 绘制一枚 2.5D 飞行亚克力体素立方块（顶/左/右三面明暗与高光点）。
 */
private fun DrawScope.drawMiniVoxelCube(
    center: Offset,
    radius: Float,
    baseColor: Color,
    outlineColor: Color
) {
    val r = radius
    val dy = r * 0.52f
    val top = Offset(center.x, center.y - r)
    val leftTop = Offset(center.x - r, center.y - dy)
    val rightTop = Offset(center.x + r, center.y - dy)
    val mid = Offset(center.x, center.y)
    val leftBot = Offset(center.x - r, center.y + dy)
    val rightBot = Offset(center.x + r, center.y + dy)
    val bot = Offset(center.x, center.y + r)

    val topFace = Path().apply {
        moveTo(top.x, top.y)
        lineTo(rightTop.x, rightTop.y)
        lineTo(mid.x, mid.y)
        lineTo(leftTop.x, leftTop.y)
        close()
    }
    val leftFace = Path().apply {
        moveTo(leftTop.x, leftTop.y)
        lineTo(mid.x, mid.y)
        lineTo(bot.x, bot.y)
        lineTo(leftBot.x, leftBot.y)
        close()
    }
    val rightFace = Path().apply {
        moveTo(rightTop.x, rightTop.y)
        lineTo(rightBot.x, rightBot.y)
        lineTo(bot.x, bot.y)
        lineTo(mid.x, mid.y)
        close()
    }
    drawPath(topFace, color = baseColor.copy(alpha = 0.96f))
    drawPath(leftFace, color = Color(
        red = (baseColor.red * 0.85f).coerceIn(0f, 1f),
        green = (baseColor.green * 0.85f).coerceIn(0f, 1f),
        blue = (baseColor.blue * 0.85f).coerceIn(0f, 1f),
        alpha = 1f
    ))
    drawPath(rightFace, color = Color(
        red = (baseColor.red * 0.68f).coerceIn(0f, 1f),
        green = (baseColor.green * 0.68f).coerceIn(0f, 1f),
        blue = (baseColor.blue * 0.68f).coerceIn(0f, 1f),
        alpha = 1f
    ))
    drawPath(topFace, color = Color.White.copy(alpha = 0.45f))
    val stroke = Stroke(width = 1.4f, join = StrokeJoin.Round)
    drawPath(topFace, color = outlineColor, style = stroke)
    drawPath(leftFace, color = outlineColor, style = stroke)
    drawPath(rightFace, color = outlineColor, style = stroke)
}

/**
 * 绘制一座 2.5D 等距卡通纸箱（地面投影、三面立体着色、外翻盒盖与封箱胶带）。
 */
private fun DrawScope.drawIsometricCrate(
    baseCenter: Offset,
    halfW: Float,
    depthH: Float,
    boxH: Float,
    topColor: Color,
    frontColor: Color,
    sideColor: Color,
    tapeColor: Color,
    outlineColor: Color,
    lidOpenRatio: Float
) {
    // 地面柔和椭圆投影。
    drawOval(
        color = outlineColor.copy(alpha = 0.14f),
        topLeft = Offset(baseCenter.x - halfW * 1.15f, baseCenter.y - depthH * 0.45f),
        size = Size(halfW * 2.3f, depthH * 1.1f)
    )

    val bottomFront = Offset(baseCenter.x, baseCenter.y + depthH * 0.4f)
    val bottomLeft = Offset(baseCenter.x - halfW, bottomFront.y - depthH)
    val bottomRight = Offset(baseCenter.x + halfW, bottomFront.y - depthH)

    val topFront = Offset(bottomFront.x, bottomFront.y - boxH)
    val topLeft = Offset(bottomLeft.x, bottomLeft.y - boxH)
    val topRight = Offset(bottomRight.x, bottomRight.y - boxH)
    val topBack = Offset(baseCenter.x, topLeft.y - depthH)

    // 左正面与右暗面。
    val leftWall = Path().apply {
        moveTo(topLeft.x, topLeft.y)
        lineTo(topFront.x, topFront.y)
        lineTo(bottomFront.x, bottomFront.y)
        lineTo(bottomLeft.x, bottomLeft.y)
        close()
    }
    val rightWall = Path().apply {
        moveTo(topFront.x, topFront.y)
        lineTo(topRight.x, topRight.y)
        lineTo(bottomRight.x, bottomRight.y)
        lineTo(bottomFront.x, bottomFront.y)
        close()
    }
    val mouthFace = Path().apply {
        moveTo(topBack.x, topBack.y)
        lineTo(topRight.x, topRight.y)
        lineTo(topFront.x, topFront.y)
        lineTo(topLeft.x, topLeft.y)
        close()
    }

    drawPath(mouthFace, color = sideColor)
    drawPath(leftWall, color = frontColor)
    drawPath(rightWall, color = sideColor)

    // 胶带竖条装饰。
    val tapeTopMid = Offset((topLeft.x + topFront.x) * 0.5f, (topLeft.y + topFront.y) * 0.5f)
    val tapeBotMid = Offset(tapeTopMid.x, tapeTopMid.y + boxH * 0.52f)
    drawRoundRect(
        color = tapeColor,
        topLeft = Offset(tapeTopMid.x - 3.6f, tapeTopMid.y),
        size = Size(7.2f, tapeBotMid.y - tapeTopMid.y),
        cornerRadius = CornerRadius(2f, 2f)
    )

    // 左右外翻纸箱盖（随收发脉冲轻微扇动）。
    val flapLift = 10f * lidOpenRatio.coerceIn(0f, 1f)
    val leftFlap = Path().apply {
        moveTo(topBack.x, topBack.y)
        lineTo(topLeft.x, topLeft.y)
        lineTo(topLeft.x - halfW * 0.36f, topLeft.y - 4f - flapLift)
        lineTo(topBack.x - halfW * 0.32f, topBack.y - 4f - flapLift)
        close()
    }
    val rightFlap = Path().apply {
        moveTo(topBack.x, topBack.y)
        lineTo(topRight.x, topRight.y)
        lineTo(topRight.x + halfW * 0.36f, topRight.y - 4f - flapLift)
        lineTo(topBack.x + halfW * 0.32f, topBack.y - 4f - flapLift)
        close()
    }
    drawPath(leftFlap, color = topColor)
    drawPath(rightFlap, color = topColor.copy(alpha = 0.92f))

    val stroke = Stroke(width = 2.1f, join = StrokeJoin.Round, cap = StrokeCap.Round)
    drawPath(leftWall, color = outlineColor, style = stroke)
    drawPath(rightWall, color = outlineColor, style = stroke)
    drawPath(mouthFace, color = outlineColor, style = stroke)
    drawPath(leftFlap, color = outlineColor, style = stroke)
    drawPath(rightFlap, color = outlineColor, style = stroke)
}

/**
 * 以固定小数位数格式化传输速率，配合等宽数字（`tnum`）彻底避免显示位置与宽度跳动。
 *
 * @param bytesPerSec 每秒传输字节数。
 * @return 稳定对齐的速率字符串（如 `"42.8 MB/s"`）。
 */
fun formatSteadySpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "0.0 MB/s"
    val mb = bytesPerSec / (1024.0 * 1024.0)
    return when {
        mb >= 100.0 -> String.format(Locale.US, "%.0f MB/s", mb)
        mb >= 1.0 -> String.format(Locale.US, "%.1f MB/s", mb)
        bytesPerSec >= 1024L -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
        else -> "$bytesPerSec B/s"
    }
}
