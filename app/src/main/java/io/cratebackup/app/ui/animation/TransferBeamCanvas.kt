package io.cratebackup.app.ui.animation

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.ui.components.formatSpeed
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import kotlin.math.PI
import kotlin.math.sin

/**
 * 局域网发现与高速直连 / FTP 传输实时 60/120fps 动效画布。
 *
 * 三种运行态：
 * - **设备搜索态（`isScanning = true`）**：中央卡通设备周围向外扩散柔和雷达波纹。
 * - **高速传输态（`isTransferring = true`）**：左右两端卡通设备/远程箱之间建立抛物线光束通道，
 *   8 枚发光亚克力像素数据包沿曲线流畅飞渡并附带实时速率徽章。
 * - **待机静止态**：自动退出 `withFrameNanos` 循环，零空闲 CPU 唤醒。
 *
 * @param isScanning 是否正在搜索附近局域网设备。
 * @param isTransferring 是否正在执行文件发送、接收或上传下载。
 * @param isReceiving 传输方向是否为接收/下载（`true` 表示数据从右向左飞回本机）。
 * @param isFtpMode 是否为 FTP 远程模式（决定右侧终点样式与标签）。
 * @param speedBytesPerSec 当前实时传输速率（字节/秒）。
 * @param modifier 外部布局修饰符。
 */
@Composable
fun TransferBeamCanvas(
    isScanning: Boolean,
    isTransferring: Boolean,
    isReceiving: Boolean = false,
    isFtpMode: Boolean = false,
    speedBytesPerSec: Long = 0L,
    modifier: Modifier = Modifier
) {
    val isActive = isScanning || isTransferring
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current

    var elapsedSec by remember { mutableFloatStateOf(0f) }

    // 仅在搜索或传输活跃期间运行 withFrameNanos，待机时零唤醒。
    LaunchedEffect(isActive) {
        if (!isActive) return@LaunchedEffect
        var lastNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastNanos != 0L) {
                    val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    elapsedSec += dt
                }
                lastNanos = frameNanos
            }
        }
    }

    val shape = RoundedCornerShape(18.dp)
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(12f, 10f), 0f) }
    val primaryColor = scheme.primary
    val borderColor = if (isMd3) scheme.outlineVariant else semantics.borderColor
    val surfaceBg = scheme.surfaceContainerLow

    Box(
        modifier = modifier
            .clip(shape)
            .background(surfaceBg)
            .border(if (isMd3) 1.dp else 1.5.dp, borderColor, shape)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            if (isScanning && !isTransferring) {
                drawRadarRipples(
                    drawScope = this,
                    center = Offset(w * 0.5f, h * 0.52f),
                    elapsedSec = elapsedSec,
                    ringColor = primaryColor,
                    outlineColor = borderColor
                )
            } else {
                drawTransferBeam(
                    drawScope = this,
                    elapsedSec = elapsedSec,
                    isTransferring = isTransferring,
                    isReceiving = isReceiving,
                    isFtpMode = isFtpMode,
                    primaryColor = primaryColor,
                    outlineColor = borderColor,
                    dashEffect = dashEffect
                )
            }
        }

        // 左右端点简洁中文标签（传输或待机态显示）。
        if (!isScanning || isTransferring) {
            Text(
                text = "本机",
                style = MaterialTheme.typography.labelSmall.copy(
                    color = scheme.onSurfaceVariant,
                    fontWeight = FontWeight.Bold
                ),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 16.dp, bottom = 8.dp)
            )
            Text(
                text = if (isFtpMode) "远程目录" else "目标设备",
                style = MaterialTheme.typography.labelSmall.copy(
                    color = scheme.onSurfaceVariant,
                    fontWeight = FontWeight.Bold
                ),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 14.dp, bottom = 8.dp)
            )
        } else {
            Text(
                text = "正在搜索附近设备...",
                style = MaterialTheme.typography.labelSmall.copy(
                    color = scheme.primary,
                    fontWeight = FontWeight.Bold
                ),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 8.dp)
            )
        }

        // 活跃传输时顶部居中显示实时速率胶囊。
        if (isTransferring && speedBytesPerSec > 0L) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 8.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(semantics.accentContainer)
                    .padding(horizontal = 10.dp, vertical = 3.dp)
            ) {
                Text(
                    text = formatSpeed(speedBytesPerSec),
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = semantics.onAccentContainer,
                        fontWeight = FontWeight.ExtraBold
                    )
                )
            }
        }
    }
}

/**
 * 绘制局域网搜索态的同心脉冲雷达波纹与中心卡通设备盒。
 */
private fun drawRadarRipples(
    drawScope: DrawScope,
    center: Offset,
    elapsedSec: Float,
    ringColor: Color,
    outlineColor: Color
) {
    val maxRadius = minOf(drawScope.size.width, drawScope.size.height) * 0.44f
    for (i in 0 until 3) {
        val phase = ((elapsedSec * 0.65f) + i / 3f) % 1f
        val r = 16f + phase * maxRadius
        val alpha = (1f - phase) * 0.55f
        drawScope.drawCircle(
            color = ringColor.copy(alpha = alpha),
            radius = r,
            center = center,
            style = Stroke(width = 2.6f)
        )
    }

    // 中央卡通设备小盒。
    val boxW = 34f
    val boxH = 28f
    drawScope.drawRoundRect(
        color = CrateColors.CardboardLight,
        topLeft = Offset(center.x - boxW * 0.5f, center.y - boxH * 0.5f),
        size = Size(boxW, boxH),
        cornerRadius = CornerRadius(7f, 7f)
    )
    drawScope.drawRoundRect(
        color = outlineColor,
        topLeft = Offset(center.x - boxW * 0.5f, center.y - boxH * 0.5f),
        size = Size(boxW, boxH),
        cornerRadius = CornerRadius(7f, 7f),
        style = Stroke(width = 2.2f)
    )
    drawScope.drawCircle(
        color = CrateColors.TapeAmber,
        radius = 4.5f,
        center = center
    )
}

/**
 * 绘制双端卡通纸箱之间的抛物线数据包光束与 8 枚飞行亚克力像素块。
 */
private fun drawTransferBeam(
    drawScope: DrawScope,
    elapsedSec: Float,
    isTransferring: Boolean,
    isReceiving: Boolean,
    isFtpMode: Boolean,
    primaryColor: Color,
    outlineColor: Color,
    dashEffect: PathEffect
) {
    val w = drawScope.size.width
    val h = drawScope.size.height
    val leftCenter = Offset(w * 0.16f, h * 0.54f)
    val rightCenter = Offset(w * 0.84f, h * 0.54f)
    val ctrl = Offset(w * 0.50f, h * 0.12f)

    // 绘制虚线抛物线引导轨迹（16 段折线零 Path 分配）。
    val steps = 16
    var prev = leftCenter
    for (s in 1..steps) {
        val t = s / steps.toFloat()
        val pt = IsometricMath.evalQuadraticBezier(leftCenter, ctrl, rightCenter, t)
        drawScope.drawLine(
            color = primaryColor.copy(alpha = if (isTransferring) 0.42f else 0.20f),
            start = prev,
            end = pt,
            strokeWidth = 2.4f,
            cap = StrokeCap.Round,
            pathEffect = dashEffect
        )
        prev = pt
    }

    // 活跃传输时绘制 8 枚发光亚克力像素数据包沿抛物线流畅飞渡。
    if (isTransferring) {
        val packetColors = AcrylicVoxelCubeState.DEFAULT_PALETTE
        val p0 = if (isReceiving) rightCenter else leftCenter
        val p2 = if (isReceiving) leftCenter else rightCenter
        for (i in 0 until 8) {
            val t = ((elapsedSec * 0.85f) + i / 8f) % 1f
            val pos = IsometricMath.evalQuadraticBezier(p0, ctrl, p2, t)
            val color = packetColors[i % packetColors.size]
            val pulse = 0.85f + 0.25f * sin(t * PI.toFloat())
            val r = 7.5f * pulse
            // 光晕尾迹。
            drawScope.drawCircle(
                color = color.copy(alpha = 0.28f),
                radius = r * 1.65f,
                center = pos
            )
            // 像素块本体。
            drawScope.drawRoundRect(
                color = color,
                topLeft = Offset(pos.x - r, pos.y - r),
                size = Size(r * 2f, r * 2f),
                cornerRadius = CornerRadius(3.5f, 3.5f)
            )
            drawScope.drawRoundRect(
                color = Color.White.copy(alpha = 0.72f),
                topLeft = Offset(pos.x - r * 0.65f, pos.y - r * 0.65f),
                size = Size(r * 0.75f, r * 0.35f),
                cornerRadius = CornerRadius(2f, 2f)
            )
        }
    }

    // 左端：本机卡通箱。
    drawEndpointBox(
        drawScope = drawScope,
        center = leftCenter,
        fill = CrateColors.CardboardLight,
        tape = CrateColors.TapeAmber,
        outline = outlineColor
    )

    // 右端：目标设备箱 / FTP 云端箱。
    drawEndpointBox(
        drawScope = drawScope,
        center = rightCenter,
        fill = if (isFtpMode) CrateColors.AcrylicCyan.copy(alpha = 0.65f) else CrateColors.CardboardMid,
        tape = if (isFtpMode) CrateColors.StampGreen else CrateColors.TapeAmber,
        outline = outlineColor
    )
}

/**
 * 绘制左/右端点的迷你卡通纸箱图标。
 */
private fun drawEndpointBox(
    drawScope: DrawScope,
    center: Offset,
    fill: Color,
    tape: Color,
    outline: Color
) {
    val bw = 38f
    val bh = 30f
    drawScope.drawRoundRect(
        color = fill,
        topLeft = Offset(center.x - bw * 0.5f, center.y - bh * 0.5f),
        size = Size(bw, bh),
        cornerRadius = CornerRadius(8f, 8f)
    )
    drawScope.drawRect(
        color = tape,
        topLeft = Offset(center.x - 5f, center.y - bh * 0.5f + 1.5f),
        size = Size(10f, bh * 0.45f)
    )
    drawScope.drawRoundRect(
        color = outline,
        topLeft = Offset(center.x - bw * 0.5f, center.y - bh * 0.5f),
        size = Size(bw, bh),
        cornerRadius = CornerRadius(8f, 8f),
        style = Stroke(width = 2.2f)
    )
}
