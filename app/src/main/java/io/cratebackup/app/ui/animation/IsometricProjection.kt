package io.cratebackup.app.ui.animation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * 2.5D 等轴测绘制零分配复用缓冲区。
 *
 * 在 60/120fps 的 Compose `Canvas` 绘制循环中复用 [Path] 与坐标数组，
 * 避免每帧产生大量短期对象引发 GC 卡顿。
 */
class IsoDrawScratch {
    /** 复用的通用多边形绘制路径（面片填充/描边）。 */
    val pathA: Path = Path()

    /** 复用的次级绘制路径（高光反射/胶带/折耳）。 */
    val pathB: Path = Path()

    /** 复用的阴影与轮廓路径。 */
    val pathC: Path = Path()

    /** 复用的 2D 投影坐标输出缓冲区 `[x, y]`。 */
    val pt: FloatArray = FloatArray(2)

    /** 复用的 8 个体素/长方体顶点投影屏幕坐标（16 个 float：x0,y0..x7,y7）。 */
    val corners: FloatArray = FloatArray(16)
}

/**
 * 45° 等轴测（2.5D Isometric）投影与缓动数学工具集。
 *
 * 坐标系约定：
 * - `gx`：朝向左前下方（正方向向屏幕左下方延伸）。
 * - `gy`：朝向右前下方（正方向向屏幕右下方延伸）。
 * - `gz`：垂直向上（正方向向屏幕正上方延伸）。
 * 水平面旋转 45° 面向用户，俯视角采用经典等轴测比例（水平 `cos(30°)≈0.866`，垂直 `sin(30°)=0.5`）。
 */
object IsometricMath {
    /** 等轴测水平缩放系数 cos(30°)。 */
    const val ISO_COS: Float = 0.8660254f

    /** 等轴测垂直压缩系数 sin(30°)。 */
    const val ISO_SIN: Float = 0.5f

    /**
     * 将逻辑等轴测 3D 坐标 `(gx, gy, gz)` 投影到屏幕 2D 坐标并写入 [out]。
     *
     * @param gx 左前轴坐标。
     * @param gy 右前轴坐标。
     * @param gz 垂直高度轴坐标。
     * @param originX 投影原点屏幕 X。
     * @param originY 投影原点屏幕 Y。
     * @param unitX X/Y 单位像素长度。
     * @param unitZ Z 轴单位像素高度（默认与 [unitX] 一致）。
     * @param out 长度为 2 的输出浮点数组，`out[0]=screenX, out[1]=screenY`。
     */
    fun project(
        gx: Float,
        gy: Float,
        gz: Float,
        originX: Float,
        originY: Float,
        unitX: Float,
        unitZ: Float = unitX,
        out: FloatArray
    ) {
        out[0] = originX + (gy - gx) * ISO_COS * unitX
        out[1] = originY + (gx + gy) * ISO_SIN * unitX - gz * unitZ
    }

    /**
     * 计算二次贝塞尔曲线在参数 `t ∈ [0, 1]` 处的 2D 点。
     *
     * @param p0 起点。
     * @param p1 控制点（决定抛物线最高拱度）。
     * @param p2 终点。
     * @param t 归一化进度 `0f..1f`。
     * @return 曲线上的 2D 坐标。
     */
    fun evalQuadraticBezier(p0: Offset, p1: Offset, p2: Offset, t: Float): Offset {
        val u = 1f - t
        val x = u * u * p0.x + 2f * u * t * p1.x + t * t * p2.x
        val y = u * u * p0.y + 2f * u * t * p1.y + t * t * p2.y
        return Offset(x, y)
    }

    /**
     * 三次平滑缓入缓出函数。
     *
     * @param t 归一化时间 `0f..1f`。
     * @return 缓动后的进度值。
     */
    fun easeInOutCubic(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return if (x < 0.5f) {
            4f * x * x * x
        } else {
            1f - (-2f * x + 2f).pow(3) / 2f
        }
    }

    /**
     * 带弹性过冲的回弹缓出函数，用于亚克力体素落地弹跳与印章盖章冲击。
     *
     * @param t 归一化时间 `0f..1f`。
     * @param overshoot 过冲强度系数，默认 `1.70158f`。
     * @return 缓动后的弹性值（峰值略大于 1.0）。
     */
    fun easeOutBack(t: Float, overshoot: Float = 1.70158f): Float {
        val x = t.coerceIn(0f, 1f)
        val c3 = overshoot + 1f
        val xm = x - 1f
        return 1f + c3 * xm * xm * xm + overshoot * xm * xm
    }

    /**
     * 阻尼弹性振荡函数，用于纸箱接住亚克力方块时的果冻挤压拉伸回弹。
     *
     * @param t 归一化时间 `0f..1f`。
     * @return 围绕 0 衰减的弹性振幅值。
     */
    fun dampedBounceWave(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        val decay = kotlin.math.exp(-5.5f * x)
        return decay * sin(x * 3.5f * PI.toFloat())
    }

    /**
     * 提亮颜色（向纯白线性插值），用于亚克力顶面高光计算。
     *
     * @param color 基准颜色。
     * @param amount 提亮比例 `0f..1f`。
     * @param alpha 可选覆盖透明度。
     * @return 提亮后的颜色。
     */
    fun lighten(color: Color, amount: Float, alpha: Float = color.alpha): Color {
        val f = amount.coerceIn(0f, 1f)
        return Color(
            red = color.red + (1f - color.red) * f,
            green = color.green + (1f - color.green) * f,
            blue = color.blue + (1f - color.blue) * f,
            alpha = alpha
        )
    }

    /**
     * 加深颜色（向暗部压暗），用于亚克力右侧面与阴影面计算。
     *
     * @param color 基准颜色。
     * @param amount 加深比例 `0f..1f`。
     * @param alpha 可选覆盖透明度。
     * @return 加深后的颜色。
     */
    fun darken(color: Color, amount: Float, alpha: Float = color.alpha): Color {
        val f = 1f - amount.coerceIn(0f, 1f)
        return Color(
            red = color.red * f,
            green = color.green * f,
            blue = color.blue * f,
            alpha = alpha
        )
    }
}
