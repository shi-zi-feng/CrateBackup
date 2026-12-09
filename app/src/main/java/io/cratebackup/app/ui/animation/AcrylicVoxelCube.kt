package io.cratebackup.app.ui.animation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.cratebackup.app.ui.theme.CrateColors

/**
 * 45° 等轴测 4×4×4（64 体素）半透明亚克力像素立方体状态容器。
 *
 * 每个体素独立维护落地状态、色值与回弹动画计时器，保证每枚切片落入立方体时
 * 都能呈现 Q 弹的果冻缩放效果与晶莹剔透的亚克力玻璃折射层次。
 */
class AcrylicVoxelCubeState {
    /** 64 枚体素的着陆状态标记（`true` 表示已落位可见）。 */
    val landed: BooleanArray = BooleanArray(TOTAL_VOXELS)

    /** 64 枚体素的落地弹跳进度（`0f..1f`，1f 表示弹跳完成）。 */
    val popProgress: FloatArray = FloatArray(TOTAL_VOXELS)

    /** 64 枚体素的亚克力基准着色。 */
    val colors: Array<Color> = Array(TOTAL_VOXELS) { DEFAULT_PALETTE[it % DEFAULT_PALETTE.size] }

    /** 当前已落位体素总数。 */
    var landedCount: Int = 0
        private set

    /**
     * 清空立方体状态，准备下一个应用的切片组装。
     */
    fun reset() {
        for (i in 0 until TOTAL_VOXELS) {
            landed[i] = false
            popProgress[i] = 0f
            colors[i] = DEFAULT_PALETTE[i % DEFAULT_PALETTE.size]
        }
        landedCount = 0
    }

    /**
     * 标记指定索引体素已落位并启动回弹动画。
     *
     * @param voxelIndex 体素索引（`0..63`）。
     * @param color 该体素的亚克力颜色。
     */
    fun landVoxel(voxelIndex: Int, color: Color) {
        val idx = voxelIndex.coerceIn(0, TOTAL_VOXELS - 1)
        if (!landed[idx]) {
            landed[idx] = true
            landedCount++
        }
        colors[idx] = color
        popProgress[idx] = 0.01f
    }

    /**
     * 立即填满所有 64 枚体素（用于快速跳入打包阶段或空闲预览）。
     *
     * @param palette 调色板颜色列表。
     */
    fun fillAllImmediately(palette: List<Color>) {
        val safePalette = if (palette.isEmpty()) DEFAULT_PALETTE else palette
        for (i in 0 until TOTAL_VOXELS) {
            landed[i] = true
            popProgress[i] = 1f
            colors[i] = safePalette[i % safePalette.size]
        }
        landedCount = TOTAL_VOXELS
    }

    /**
     * 推进所有已落位体素的弹性回弹动画。
     *
     * @param dtSec 帧间隔时间（秒）。
     */
    fun step(dtSec: Float) {
        val speed = 4.2f
        for (i in 0 until TOTAL_VOXELS) {
            if (landed[i] && popProgress[i] < 1f) {
                popProgress[i] = (popProgress[i] + dtSec * speed).coerceAtMost(1f)
            }
        }
    }

    companion object {
        /** 立方体每边体素数（4×4×4）。 */
        const val GRID_DIM: Int = 4

        /** 体素总数（64 块）。 */
        const val TOTAL_VOXELS: Int = GRID_DIM * GRID_DIM * GRID_DIM

        /** 当应用未提供主色调时使用的默认明亮亚克力调色板。 */
        val DEFAULT_PALETTE: List<Color> = listOf(
            CrateColors.AcrylicCyan,
            CrateColors.AcrylicCoral,
            CrateColors.AcrylicMint,
            CrateColors.TapeAmber,
            CrateColors.AcrylicViolet
        )
    }
}

/**
 * 45° 等轴测亚克力像素立方体渲染器（零分配绘制）。
 *
 * 严格遵循画家算法（Painter's Algorithm）深度排序：
 * 1. 先绘制地面柔和投射阴影与工坊基座标线。
 * 2. 按 `z = 0..3`（从底到顶）、`x = 0..3`、`y = 0..3`（从后到前）逐一体素绘制。
 * 3. 每个亚克力体素包含：半透明发光内核、顶面最强镜面高光 + 对角玻璃反光条、
 *    左侧面通透中调色、右侧面深邃阴影调、以及清晰白色内棱边高光。
 */
object AcrylicVoxelCubeRenderer {

    /**
     * 绘制整个 4×4×4 等轴测亚克力像素立方体。
     *
     * @param drawScope Canvas 绘制作用域。
     * @param state 立方体体素状态。
     * @param originX 立方体底面后角 `(0,0,0)` 的屏幕投影 X。
     * @param originY 立方体底面后角 `(0,0,0)` 的屏幕投影 Y。
     * @param voxelUnit 单个体素等轴测边长（像素）。
     * @param scratch 零分配绘制缓冲区。
     * @param drawFloorShadow 是否绘制地面投射阴影与空槽底座参考线（飞行入箱时设为 false）。
     * @param alphaScale 全局透明度缩放（`0f..1f`）。
     */
    fun drawCube(
        drawScope: DrawScope,
        state: AcrylicVoxelCubeState,
        originX: Float,
        originY: Float,
        voxelUnit: Float,
        scratch: IsoDrawScratch,
        drawFloorShadow: Boolean = true,
        alphaScale: Float = 1f
    ) {
        if (alphaScale <= 0.01f) return
        val dim = AcrylicVoxelCubeState.GRID_DIM

        if (drawFloorShadow) {
            drawFloorBaseAndShadow(
                drawScope = drawScope,
                originX = originX,
                originY = originY,
                voxelUnit = voxelUnit,
                fillRatio = state.landedCount / AcrylicVoxelCubeState.TOTAL_VOXELS.toFloat(),
                scratch = scratch,
                alphaScale = alphaScale
            )
        }

        // 画家算法严格顺序：底到顶 (z: 0..3)，后到前 (x: 0..3, y: 0..3)。
        for (z in 0 until dim) {
            for (x in 0 until dim) {
                for (y in 0 until dim) {
                    val idx = z * 16 + y * 4 + x
                    if (!state.landed[idx]) continue

                    val pop = IsometricMath.easeOutBack(state.popProgress[idx], overshoot = 1.9f)
                        .coerceIn(0.15f, 1.18f)
                    drawAcrylicVoxel(
                        drawScope = drawScope,
                        gx = x.toFloat(),
                        gy = y.toFloat(),
                        gz = z.toFloat(),
                        scale = pop,
                        baseColor = state.colors[idx],
                        originX = originX,
                        originY = originY,
                        voxelUnit = voxelUnit,
                        scratch = scratch,
                        alphaScale = alphaScale
                    )
                }
            }
        }
    }

    /**
     * 绘制左下角工坊底座的等轴测投影阴影与淡淡的 4×4 组装参考网格。
     *
     * @param drawScope Canvas 绘制作用域。
     * @param originX 立方体原点 X。
     * @param originY 立方体原点 Y。
     * @param voxelUnit 单体素尺寸。
     * @param fillRatio 当前填充率（`0f..1f`），控制阴影深度。
     * @param scratch 路径缓冲区。
     * @param alphaScale 全局透明度。
     */
    private fun drawFloorBaseAndShadow(
        drawScope: DrawScope,
        originX: Float,
        originY: Float,
        voxelUnit: Float,
        fillRatio: Float,
        scratch: IsoDrawScratch,
        alphaScale: Float
    ) {
        val d = AcrylicVoxelCubeState.GRID_DIM.toFloat()
        val pad = 0.25f

        // 投射阴影菱形（略微向右下偏移）。
        val shadowPath = scratch.pathC
        shadowPath.reset()
        IsometricMath.project(-pad, -pad, 0f, originX + 4f, originY + 6f, voxelUnit, voxelUnit, scratch.pt)
        shadowPath.moveTo(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(d + pad, -pad, 0f, originX + 4f, originY + 6f, voxelUnit, voxelUnit, scratch.pt)
        shadowPath.lineTo(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(d + pad, d + pad, 0f, originX + 4f, originY + 6f, voxelUnit, voxelUnit, scratch.pt)
        shadowPath.lineTo(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(-pad, d + pad, 0f, originX + 4f, originY + 6f, voxelUnit, voxelUnit, scratch.pt)
        shadowPath.lineTo(scratch.pt[0], scratch.pt[1])
        shadowPath.close()

        val shadowAlpha = (0.08f + 0.14f * fillRatio) * alphaScale
        drawScope.drawPath(
            path = shadowPath,
            color = CrateColors.InkOutline.copy(alpha = shadowAlpha)
        )

        // 底座 4×4 浅牛皮纸组装标线框。
        val basePath = scratch.pathA
        basePath.reset()
        IsometricMath.project(0f, 0f, 0f, originX, originY, voxelUnit, voxelUnit, scratch.pt)
        basePath.moveTo(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(d, 0f, 0f, originX, originY, voxelUnit, voxelUnit, scratch.pt)
        basePath.lineTo(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(d, d, 0f, originX, originY, voxelUnit, voxelUnit, scratch.pt)
        basePath.lineTo(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(0f, d, 0f, originX, originY, voxelUnit, voxelUnit, scratch.pt)
        basePath.lineTo(scratch.pt[0], scratch.pt[1])
        basePath.close()

        drawScope.drawPath(
            path = basePath,
            color = CrateColors.KraftPaperDeep.copy(alpha = 0.55f * alphaScale)
        )
        drawScope.drawPath(
            path = basePath,
            color = CrateColors.CardboardDark.copy(alpha = 0.45f * alphaScale),
            style = Stroke(width = 1.5f)
        )
    }

    /**
     * 绘制单个具备半透明亚克力玻璃质感的等轴测体素方块。
     *
     * @param drawScope Canvas 绘制作用域。
     * @param gx 网格 X（`0..3`）。
     * @param gy 网格 Y（`0..3`）。
     * @param gz 网格 Z（`0..3`）。
     * @param scale 弹性缩放比例。
     * @param baseColor 亚克力主色。
     * @param originX 立方体投影原点 X。
     * @param originY 立方体投影原点 Y。
     * @param voxelUnit 体素边长。
     * @param scratch 零分配绘制缓冲区。
     * @param alphaScale 全局透明度。
     */
    private fun drawAcrylicVoxel(
        drawScope: DrawScope,
        gx: Float,
        gy: Float,
        gz: Float,
        scale: Float,
        baseColor: Color,
        originX: Float,
        originY: Float,
        voxelUnit: Float,
        scratch: IsoDrawScratch,
        alphaScale: Float
    ) {
        // 留出极细微的亚克力块拼接缝隙（0.94），让 64 颗独立像素块颗粒感清晰可见。
        val half = 0.47f * scale
        val cx = gx + 0.5f
        val cy = gy + 0.5f
        val cz = gz + 0.5f

        val x0 = cx - half
        val x1 = cx + half
        val y0 = cy - half
        val y1 = cy + half
        val z0 = cz - half
        val z1 = cz + half

        // 投影可见 7 个关键顶点（顶面 4 点 + 底面可见 3 点）到 scratch.corners：
        // 0: topBack(x0,y0,z1), 1: topLeft(x1,y0,z1), 2: topFront(x1,y1,z1), 3: topRight(x0,y1,z1)
        // 4: botLeft(x1,y0,z0), 5: botFront(x1,y1,z0), 6: botRight(x0,y1,z0)
        val c = scratch.corners
        projectCorner(x0, y0, z1, originX, originY, voxelUnit, c, 0)
        projectCorner(x1, y0, z1, originX, originY, voxelUnit, c, 2)
        projectCorner(x1, y1, z1, originX, originY, voxelUnit, c, 4)
        projectCorner(x0, y1, z1, originX, originY, voxelUnit, c, 6)
        projectCorner(x1, y0, z0, originX, originY, voxelUnit, c, 8)
        projectCorner(x1, y1, z0, originX, originY, voxelUnit, c, 10)
        projectCorner(x0, y1, z0, originX, originY, voxelUnit, c, 12)

        // 1. 左侧面（朝向左前：topLeft -> topFront -> botFront -> botLeft）中调半透明亚克力。
        val leftFaceColor = IsometricMath.lighten(baseColor, 0.05f, alpha = 0.78f * alphaScale)
        val path = scratch.pathA
        path.reset()
        path.moveTo(c[2], c[3])
        path.lineTo(c[4], c[5])
        path.lineTo(c[10], c[11])
        path.lineTo(c[8], c[9])
        path.close()
        drawScope.drawPath(path = path, color = leftFaceColor)

        // 2. 右侧面（朝向右前：topFront -> topRight -> botRight -> botFront）深邃亚克力折射面。
        val rightFaceColor = IsometricMath.darken(baseColor, 0.24f, alpha = 0.84f * alphaScale)
        path.reset()
        path.moveTo(c[4], c[5])
        path.lineTo(c[6], c[7])
        path.lineTo(c[12], c[13])
        path.lineTo(c[10], c[11])
        path.close()
        drawScope.drawPath(path = path, color = rightFaceColor)

        // 3. 顶面（topBack -> topLeft -> topFront -> topRight）最亮镜面亚克力。
        val topFaceColor = IsometricMath.lighten(baseColor, 0.42f, alpha = 0.86f * alphaScale)
        path.reset()
        path.moveTo(c[0], c[1])
        path.lineTo(c[2], c[3])
        path.lineTo(c[4], c[5])
        path.lineTo(c[6], c[7])
        path.close()
        drawScope.drawPath(path = path, color = topFaceColor)

        // 4. 亚克力顶面对角玻璃高光反射带。
        val sheenPath = scratch.pathB
        sheenPath.reset()
        val mx0 = (c[0] + c[2]) * 0.5f
        val my0 = (c[1] + c[3]) * 0.5f
        val mx1 = (c[0] + c[6]) * 0.5f
        val my1 = (c[1] + c[7]) * 0.5f
        sheenPath.moveTo(c[0], c[1])
        sheenPath.lineTo(mx0, my0)
        sheenPath.lineTo(mx1, my1)
        sheenPath.close()
        drawScope.drawPath(
            path = sheenPath,
            color = Color.White.copy(alpha = 0.48f * alphaScale)
        )

        // 5. 晶莹白色内棱边高光（Y 字前棱 + 顶面亮边）。
        val rimHighlight = Color.White.copy(alpha = 0.62f * alphaScale)
        drawScope.drawLine(
            color = rimHighlight,
            start = Offset(c[2], c[3]),
            end = Offset(c[4], c[5]),
            strokeWidth = 1.2f,
            cap = StrokeCap.Round
        )
        drawScope.drawLine(
            color = rimHighlight,
            start = Offset(c[4], c[5]),
            end = Offset(c[6], c[7]),
            strokeWidth = 1.2f,
            cap = StrokeCap.Round
        )
        drawScope.drawLine(
            color = Color.White.copy(alpha = 0.45f * alphaScale),
            start = Offset(c[4], c[5]),
            end = Offset(c[10], c[11]),
            strokeWidth = 1.1f,
            cap = StrokeCap.Round
        )

        // 6. 极细暗色亚克力外框，增强像素块清晰轮廓。
        val edgeColor = IsometricMath.darken(baseColor, 0.52f, alpha = 0.42f * alphaScale)
        path.reset()
        path.moveTo(c[0], c[1])
        path.lineTo(c[2], c[3])
        path.lineTo(c[8], c[9])
        path.lineTo(c[10], c[11])
        path.lineTo(c[12], c[13])
        path.lineTo(c[6], c[7])
        path.close()
        drawScope.drawPath(
            path = path,
            color = edgeColor,
            style = Stroke(width = 1.0f, join = StrokeJoin.Round)
        )
    }

    /**
     * 辅助函数：将单个顶点投影写入 [corners] 数组的指定偏移。
     */
    private fun projectCorner(
        gx: Float,
        gy: Float,
        gz: Float,
        originX: Float,
        originY: Float,
        unit: Float,
        corners: FloatArray,
        offset: Int
    ) {
        corners[offset] = originX + (gy - gx) * IsometricMath.ISO_COS * unit
        corners[offset + 1] = originY + (gx + gy) * IsometricMath.ISO_SIN * unit - gz * unit
    }
}
