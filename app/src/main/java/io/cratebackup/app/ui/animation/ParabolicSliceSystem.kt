package io.cratebackup.app.ui.animation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import io.cratebackup.app.ui.theme.CrateColors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 单个沿抛物线飞行的亚克力图标像素切片槽位（可复用对象，零逐帧堆分配）。
 *
 * 同时支持双向飞行：
 * - 正向（`reverse = false`）：从顶部 4×4 图标像素格剥离 -> 抛物线飞向左下角 4×4×4 立方体体素槽位。
 * - 反向（`reverse = true`）：从左下角 4×4×4 立方体剥离 -> 抛物线向上飞入顶部 4×4 图标像素格完成拼图还原。
 */
class SliceParticleSlot(
    var active: Boolean = false,
    var reverse: Boolean = false,
    var voxelIndex: Int = 0,
    var iconCellIndex: Int = 0,
    var progress: Float = 0f,
    var durationSec: Float = 0.36f,
    var iconOriginNorm: Offset = Offset(0.5f, 0.14f),
    var controlArcLift: Float = 0.08f,
    var controlSpreadX: Float = 0f,
    var voxelX: Int = 0,
    var voxelY: Int = 0,
    var voxelZ: Int = 0,
    var color: Color = Color(0xFF4FD4E4),
    var spinSpeedDeg: Float = 240f,
    var initialAngleDeg: Float = 0f
)

/**
 * 双向抛物线亚克力像素切片物理系统。
 *
 * 管理固定容量的 [SliceParticleSlot] 对象池，支持：
 * - 正向打包：将顶部实时 4×4 应用图标像素格逐块切割，携带真实图标像素色与高光尾迹抛入左下角立方体。
 * - 反向恢复：将拆箱后的 4×4×4 立方体体素逐块剥离，沿向上抛物线飞入顶部 4×4 图标框重建应用图标。
 *
 * @param capacity 粒子对象池容量，默认 36。
 */
class ParabolicSliceSystem(
    private val capacity: Int = 36
) {
    /** 预分配粒子槽位数组。 */
    private val slots: Array<SliceParticleSlot> = Array(capacity) { SliceParticleSlot() }

    /** 轮询分配指针。 */
    private var nextCursor: Int = 0

    /**
     * 查询当前是否仍有正在飞行中的亚克力切片粒子。
     *
     * @return 若存在至少一枚未着陆粒子返回 `true`。
     */
    fun hasActiveParticles(): Boolean {
        for (i in 0 until capacity) {
            if (slots[i].active) return true
        }
        return false
    }

    /**
     * 清空并复位所有粒子槽位。
     */
    fun reset() {
        for (i in 0 until capacity) {
            slots[i].active = false
            slots[i].progress = 0f
        }
        nextCursor = 0
    }

    /**
     * 正向发射一枚从顶部 4×4 图标像素格飞向左下角立方体的亚克力切片。
     *
     * @param voxelIndex 目标体素索引（`0..63`）。
     * @param iconCellIndex 源 4×4 图标格子索引（`0..15`）。
     * @param color 真实图标像素颜色。
     * @param iconOriginNorm 该 4×4 图标像素格在舞台中的归一化位置。
     * @param speedMultiplier 当前动态队列倍速（`1.0f..2.4f`）。
     */
    fun emitForwardSlice(
        voxelIndex: Int,
        iconCellIndex: Int,
        color: Color,
        iconOriginNorm: Offset,
        speedMultiplier: Float = 1f
    ) {
        val idx = voxelIndex.coerceIn(0, 63)
        val slot = acquireSlot()
        val vz = idx / 16
        val rem = idx % 16
        val vx = rem % 4
        val vy = rem / 4

        val seedAngle = (idx * 1.618034f) * 2f * PI.toFloat()
        slot.active = true
        slot.reverse = false
        slot.voxelIndex = idx
        slot.iconCellIndex = iconCellIndex.coerceIn(0, 15)
        slot.progress = 0f
        slot.durationSec = ((0.30f + (idx % 4) * 0.025f) / speedMultiplier.coerceIn(0.8f, 3f))
            .coerceIn(0.11f, 0.40f)
        slot.iconOriginNorm = iconOriginNorm
        slot.controlSpreadX = cos(seedAngle) * 0.05f
        slot.controlArcLift = 0.08f + (idx % 4) * 0.02f
        slot.voxelX = vx
        slot.voxelY = vy
        slot.voxelZ = vz
        slot.color = color
        slot.spinSpeedDeg = if (idx % 2 == 0) 240f else -210f
        slot.initialAngleDeg = (idx * 27f) % 360f
    }

    /**
     * 反向发射一枚从左下角立方体向上飞往顶部 4×4 图标格重建图标的亚克力切片。
     *
     * @param voxelIndex 源体素索引（`0..63`）。
     * @param iconCellIndex 目标 4×4 图标格子索引（`0..15`）。
     * @param color 该体素的真实图标像素颜色。
     * @param iconTargetNorm 目标图标格子在舞台中的归一化位置。
     * @param speedMultiplier 当前动态队列倍速。
     */
    fun emitReverseSlice(
        voxelIndex: Int,
        iconCellIndex: Int,
        color: Color,
        iconTargetNorm: Offset,
        speedMultiplier: Float = 1f
    ) {
        val idx = voxelIndex.coerceIn(0, 63)
        val slot = acquireSlot()
        val vz = idx / 16
        val rem = idx % 16
        val vx = rem % 4
        val vy = rem / 4

        val seedAngle = (idx * 1.618034f) * 2f * PI.toFloat()
        slot.active = true
        slot.reverse = true
        slot.voxelIndex = idx
        slot.iconCellIndex = iconCellIndex.coerceIn(0, 15)
        slot.progress = 0f
        slot.durationSec = ((0.30f + (idx % 4) * 0.025f) / speedMultiplier.coerceIn(0.8f, 3f))
            .coerceIn(0.11f, 0.40f)
        slot.iconOriginNorm = iconTargetNorm
        slot.controlSpreadX = cos(seedAngle) * 0.06f
        slot.controlArcLift = 0.11f + (idx % 4) * 0.02f
        slot.voxelX = vx
        slot.voxelY = vy
        slot.voxelZ = vz
        slot.color = color
        slot.spinSpeedDeg = if (idx % 2 == 0) -240f else 220f
        slot.initialAngleDeg = (idx * 31f) % 360f
    }

    /**
     * 推进所有激活粒子的物理帧更新，并在粒子抵达终点时回调通知。
     *
     * @param dtSec 帧间隔时间（秒）。
     * @param onLanded 粒子着陆回调：参数依次为 `reverse`、`voxelIndex`、`iconCellIndex`、`color`。
     */
    fun step(
        dtSec: Float,
        onLanded: (reverse: Boolean, voxelIndex: Int, iconCellIndex: Int, color: Color) -> Unit
    ) {
        for (i in 0 until capacity) {
            val slot = slots[i]
            if (!slot.active) continue
            slot.progress += dtSec / slot.durationSec
            if (slot.progress >= 1f) {
                slot.active = false
                slot.progress = 1f
                onLanded(slot.reverse, slot.voxelIndex, slot.iconCellIndex, slot.color)
            }
        }
    }

    /**
     * 在 Compose [DrawScope] 中零堆分配绘制所有飞行中的实心卡通亚克力切片与尾迹。
     *
     * @param drawScope Canvas 绘制作用域。
     * @param cubeOriginX 左下角亚克力立方体投影原点 X。
     * @param cubeOriginY 左下角亚克力立方体投影原点 Y。
     * @param voxelUnit 单个体素等轴测边长（像素）。
     * @param scratch 零分配绘制路径缓冲区。
     */
    fun draw(
        drawScope: DrawScope,
        cubeOriginX: Float,
        cubeOriginY: Float,
        voxelUnit: Float,
        scratch: IsoDrawScratch
    ) {
        val stageW = drawScope.size.width
        val stageH = drawScope.size.height

        for (i in 0 until capacity) {
            val slot = slots[i]
            if (!slot.active) continue

            IsometricMath.project(
                gx = slot.voxelX + 0.5f,
                gy = slot.voxelY + 0.5f,
                gz = slot.voxelZ + 0.5f,
                originX = cubeOriginX,
                originY = cubeOriginY,
                unitX = voxelUnit,
                unitZ = voxelUnit,
                out = scratch.pt
            )
            val voxelPt = Offset(scratch.pt[0], scratch.pt[1])
            val iconPt = Offset(slot.iconOriginNorm.x * stageW, slot.iconOriginNorm.y * stageH)

            val p0 = if (slot.reverse) voxelPt else iconPt
            val p2 = if (slot.reverse) iconPt else voxelPt
            val p1 = Offset(
                x = (p0.x * 0.48f + p2.x * 0.52f) + slot.controlSpreadX * stageW,
                y = minOf(p0.y, p2.y) - slot.controlArcLift * stageH
            )

            // 3 枚渐变发光尾迹光点。
            for (trailStep in 3 downTo 1) {
                val tt = (slot.progress - trailStep * 0.055f).coerceIn(0f, 1f)
                if (tt <= 0f) continue
                val trailPos = IsometricMath.evalQuadraticBezier(p0, p1, p2, tt)
                val trailRadius = voxelUnit * (0.44f - trailStep * 0.08f)
                val trailAlpha = (0.48f - trailStep * 0.12f).coerceAtLeast(0.06f)
                drawScope.drawCircle(
                    color = IsometricMath.lighten(slot.color, 0.30f, alpha = trailAlpha),
                    radius = trailRadius,
                    center = trailPos
                )
            }

            val pos = IsometricMath.evalQuadraticBezier(p0, p1, p2, slot.progress)
            val angleDeg = slot.initialAngleDeg + slot.spinSpeedDeg * slot.progress
            val scale = 0.78f + 0.34f * sin(slot.progress * PI.toFloat())
            val size = voxelUnit * 0.96f * scale

            drawScope.withTransform({
                translate(left = pos.x, top = pos.y)
                rotate(degrees = angleDeg, pivot = Offset.Zero)
            }) {
                // 柔和外发光光晕。
                drawCircle(
                    color = slot.color.copy(alpha = 0.25f),
                    radius = size * 1.05f,
                    center = Offset.Zero
                )

                // 厚实卡通亚克力方块切片（饱满填充 + 白色高光条 + 墨线描边）。
                val path = scratch.pathA
                path.reset()
                path.moveTo(0f, -size * 0.72f)
                path.lineTo(size * 0.72f, 0f)
                path.lineTo(0f, size * 0.72f)
                path.lineTo(-size * 0.72f, 0f)
                path.close()

                drawPath(
                    path = path,
                    color = IsometricMath.lighten(slot.color, 0.18f, alpha = 0.96f)
                )
                drawLine(
                    color = Color.White.copy(alpha = 0.85f),
                    start = Offset(-size * 0.32f, -size * 0.24f),
                    end = Offset(size * 0.24f, -size * 0.32f),
                    strokeWidth = 2.0f,
                    cap = StrokeCap.Round
                )
                drawPath(
                    path = path,
                    color = CrateColors.InkOutline.copy(alpha = 0.85f),
                    style = Stroke(width = 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }
        }
    }

    /**
     * 获取下一个可用粒子槽位；池满时复用最老槽位避免崩溃。
     */
    private fun acquireSlot(): SliceParticleSlot {
        for (offset in 0 until capacity) {
            val idx = (nextCursor + offset) % capacity
            if (!slots[idx].active) {
                nextCursor = (idx + 1) % capacity
                return slots[idx]
            }
        }
        val reused = slots[nextCursor]
        nextCursor = (nextCursor + 1) % capacity
        return reused
    }
}
