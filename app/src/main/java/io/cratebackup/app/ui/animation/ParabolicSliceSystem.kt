package io.cratebackup.app.ui.animation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 单个沿抛物线飞行的亚克力数据切片粒子槽位（可复用对象，避免逐帧分配）。
 *
 * @property active 当前槽位是否处于激活飞行中。
 * @property voxelIndex 目标体素索引（`0..63`，对应 4×4×4 立方体）。
 * @property progress 归一化飞行进度（`0f..1f`）。
 * @property durationSec 飞行总时长（秒）。
 * @property startNorm 起点归一化舞台坐标（相对于舞台宽高 `0..1`）。
 * @property controlNorm 二次贝塞尔抛物线控制点归一化坐标。
 * @property targetVoxelX 目标体素 X 索引（`0..3`）。
 * @property targetVoxelY 目标体素 Y 索引（`0..3`）。
 * @property targetVoxelZ 目标体素 Z 索引（`0..3`）。
 * @property color 亚克力切片主色（提取自当前应用图标色板）。
 * @property spinSpeedDeg 每秒旋转角速度（度）。
 * @property initialAngleDeg 初始倾角（度）。
 */
class SliceParticleSlot(
    var active: Boolean = false,
    var voxelIndex: Int = 0,
    var progress: Float = 0f,
    var durationSec: Float = 0.42f,
    var startNorm: Offset = Offset(0.5f, 0.08f),
    var controlNorm: Offset = Offset(0.28f, 0.02f),
    var targetVoxelX: Int = 0,
    var targetVoxelY: Int = 0,
    var targetVoxelZ: Int = 0,
    var color: Color = Color(0xFF4FD4E4),
    var spinSpeedDeg: Float = 240f,
    var initialAngleDeg: Float = 0f
)

/**
 * 抛物线切片粒子物理系统。
 *
 * 管理固定容量的 [SliceParticleSlot] 对象池：当 Rust 备份进度 `chunkIndex` 推进（`0..64`）时，
 * 切片从顶部扫描区剥离并沿二次贝塞尔抛物线轨迹（带重力拱度、轻微旋转与尾迹发光点）
 * 飞向左下角的 4×4×4 等轴测亚克力像素立方体精准落位。
 *
 * @param capacity 粒子对象池容量，默认 32 以覆盖极速打包并发飞行。
 */
class ParabolicSliceSystem(
    private val capacity: Int = 32
) {
    /** 预分配的粒子槽位数组。 */
    private val slots: Array<SliceParticleSlot> = Array(capacity) { SliceParticleSlot() }

    /** 轮询分配指针。 */
    private var nextCursor: Int = 0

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
     * 为指定体素索引发射一枚抛物线亚克力切片粒子。
     *
     * @param voxelIndex 目标体素索引（`0..63`）。
     * @param color 切片亚克力主色。
     * @param originNorm 发射起点归一化坐标（默认顶部居中应用扫描口）。
     */
    fun emitSlice(
        voxelIndex: Int,
        color: Color,
        originNorm: Offset = Offset(0.50f, 0.07f)
    ) {
        val idx = voxelIndex.coerceIn(0, 63)
        val slot = acquireSlot()
        val vz = idx / 16
        val rem = idx % 16
        val vx = rem % 4
        val vy = rem / 4

        // 使用确定性伪随机扰动，让连续切片呈现自然散射的抛物线扇面。
        val seedAngle = (idx * 1.618034f) * 2f * PI.toFloat()
        val spreadX = cos(seedAngle) * 0.055f
        val arcLift = 0.05f + ((idx % 5) * 0.018f)

        slot.active = true
        slot.voxelIndex = idx
        slot.progress = 0f
        slot.durationSec = 0.34f + (idx % 4) * 0.03f
        slot.startNorm = Offset(
            x = (originNorm.x + spreadX * 0.5f).coerceIn(0.25f, 0.75f),
            y = originNorm.y
        )
        slot.controlNorm = Offset(
            x = (originNorm.x * 0.45f + 0.14f + spreadX).coerceIn(0.08f, 0.55f),
            y = (originNorm.y - arcLift).coerceAtLeast(-0.08f)
        )
        slot.targetVoxelX = vx
        slot.targetVoxelY = vy
        slot.targetVoxelZ = vz
        slot.color = color
        slot.spinSpeedDeg = if (idx % 2 == 0) 260f else -220f
        slot.initialAngleDeg = (idx * 29f) % 360f
    }

    /**
     * 推进所有激活粒子的物理帧更新，并在粒子抵达终点时触发回调。
     *
     * @param dtSec 帧间隔时间（秒）。
     * @param onLanded 粒子抵达目标体素索引时的回调。
     */
    fun step(dtSec: Float, onLanded: (voxelIndex: Int, color: Color) -> Unit) {
        for (i in 0 until capacity) {
            val slot = slots[i]
            if (!slot.active) continue
            slot.progress += dtSec / slot.durationSec
            if (slot.progress >= 1f) {
                slot.active = false
                slot.progress = 1f
                onLanded(slot.voxelIndex, slot.color)
            }
        }
    }

    /**
     * 在 Compose [DrawScope] 中无堆分配绘制所有飞行中的亚克力切片与尾迹。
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

            // 计算该粒子目标体素在屏幕上的精准等轴测投影落点。
            IsometricMath.project(
                gx = slot.targetVoxelX + 0.5f,
                gy = slot.targetVoxelY + 0.5f,
                gz = slot.targetVoxelZ + 0.5f,
                originX = cubeOriginX,
                originY = cubeOriginY,
                unitX = voxelUnit,
                unitZ = voxelUnit,
                out = scratch.pt
            )
            val p2 = Offset(scratch.pt[0], scratch.pt[1])
            val p0 = Offset(slot.startNorm.x * stageW, slot.startNorm.y * stageH)
            val p1 = Offset(slot.controlNorm.x * stageW, slot.controlNorm.y * stageH)

            // 绘制 3 枚渐变发光尾迹光点。
            for (trailStep in 3 downTo 1) {
                val tt = (slot.progress - trailStep * 0.055f).coerceIn(0f, 1f)
                if (tt <= 0f) continue
                val trailPos = IsometricMath.evalQuadraticBezier(p0, p1, p2, tt)
                val trailRadius = voxelUnit * (0.42f - trailStep * 0.08f)
                val trailAlpha = (0.45f - trailStep * 0.11f).coerceAtLeast(0.05f)
                drawScope.drawCircle(
                    color = IsometricMath.lighten(slot.color, 0.35f, alpha = trailAlpha),
                    radius = trailRadius,
                    center = trailPos
                )
            }

            // 计算当前切片位置与旋转角度。
            val pos = IsometricMath.evalQuadraticBezier(p0, p1, p2, slot.progress)
            val angleDeg = slot.initialAngleDeg + slot.spinSpeedDeg * slot.progress
            val scale = 0.72f + 0.36f * sin(slot.progress * PI.toFloat())
            val size = voxelUnit * 0.92f * scale

            drawScope.withTransform({
                translate(left = pos.x, top = pos.y)
                rotate(degrees = angleDeg, pivot = Offset.Zero)
            }) {
                // 柔和外发光光晕。
                drawCircle(
                    color = slot.color.copy(alpha = 0.28f),
                    radius = size * 1.05f,
                    center = Offset.Zero
                )

                // 迷你等轴测菱形亚克力切片本体。
                val path = scratch.pathA
                path.reset()
                path.moveTo(0f, -size * 0.75f)
                path.lineTo(size * 0.75f, 0f)
                path.lineTo(0f, size * 0.75f)
                path.lineTo(-size * 0.75f, 0f)
                path.close()

                drawPath(
                    path = path,
                    color = IsometricMath.lighten(slot.color, 0.25f, alpha = 0.88f)
                )
                drawPath(
                    path = path,
                    color = Color.White.copy(alpha = 0.82f),
                    style = Stroke(width = 1.6f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }
        }
    }

    /**
     * 获取下一个可用粒子槽位；若池满则复用最老槽位并避免崩溃。
     *
     * @return 可写入的 [SliceParticleSlot]。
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
