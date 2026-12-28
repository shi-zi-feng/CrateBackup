package io.cratebackup.app.ui.animation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.cratebackup.app.ui.theme.CrateColors

/**
 * 45° 等轴测 4×4×4（64 体素）实心卡通亚克力像素立方体状态容器。
 *
 * 每个体素独立维护着陆状态、真实图标像素颜色与弹性回弹计时器，支持：
 * - 正向打包（`landVoxel`）：切片从顶部 4×4 真实图标网格飞落并逐块拼装成实心亚克力立方体。
 * - 反向还原（`unlandVoxel`）：体素从已成型立方体逐块剥离并向上飞回图标网格重建应用图标。
 */
class AcrylicVoxelCubeState {
    /** 64 枚体素的着陆状态标记（`true` 表示当前存在于立方体中）。 */
    val landed: BooleanArray = BooleanArray(TOTAL_VOXELS)

    /** 64 枚体素的弹性缩放进度（`0f..1f`，1f 表示静止成型）。 */
    val popProgress: FloatArray = FloatArray(TOTAL_VOXELS)

    /** 64 枚体素的卡通亚克力着色（映射自真实应用图标 4×4 像素矩阵）。 */
    val colors: Array<Color> = Array(TOTAL_VOXELS) { DEFAULT_PALETTE[it % DEFAULT_PALETTE.size] }

    /** 当前存在于立方体中的体素总数。 */
    var landedCount: Int = 0
        private set

    /**
     * 清空立方体状态，准备下一次切片组装。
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
     * 标记指定索引体素着陆并触发 Q 弹回弹动效。
     *
     * @param voxelIndex 体素索引（`0..63`）。
     * @param color 该体素对应的图标像素颜色。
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
     * 从立方体中剥离指定索引体素（用于反向拆箱恢复动画）。
     *
     * @param voxelIndex 要剥离的体素索引（`0..63`）。
     * @return 被剥离体素的亚克力颜色。
     */
    fun unlandVoxel(voxelIndex: Int): Color {
        val idx = voxelIndex.coerceIn(0, TOTAL_VOXELS - 1)
        val c = colors[idx]
        if (landed[idx]) {
            landed[idx] = false
            popProgress[idx] = 0f
            landedCount = (landedCount - 1).coerceAtLeast(0)
        }
        return c
    }

    /**
     * 立即按 4×4 真实图标像素矩阵填满全部 64 枚体素（用于打包起飞兜底或反向拆箱初始态）。
     *
     * @param iconGrid16 16 色真实图标像素矩阵（按行优先 `0..15`）；若为空则回退至 [fallbackPalette]。
     * @param fallbackPalette 备用主色调列表。
     */
    fun fillFromIconGrid(iconGrid16: List<Color>, fallbackPalette: List<Color>) {
        val safeFallback = if (fallbackPalette.isEmpty()) DEFAULT_PALETTE else fallbackPalette
        for (i in 0 until TOTAL_VOXELS) {
            landed[i] = true
            popProgress[i] = 1f
            colors[i] = if (iconGrid16.size >= 16) {
                iconGrid16[i % 16]
            } else {
                safeFallback[i % safeFallback.size]
            }
        }
        landedCount = TOTAL_VOXELS
    }

    /**
     * 查询当前是否仍有体素处于落地回弹动画中。
     *
     * @return 若存在未回弹完成的体素返回 `true`。
     */
    fun hasSettlingPop(): Boolean {
        for (i in 0 until TOTAL_VOXELS) {
            if (landed[i] && popProgress[i] < 1f) return true
        }
        return false
    }

    /**
     * 推进所有已落位体素的弹性回弹动画。
     *
     * @param dtSec 帧间隔时间（秒）。
     */
    fun step(dtSec: Float) {
        val speed = 4.8f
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

        /** 缺省明亮卡通亚克力调色板。 */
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
 * 45° 等轴测「厚实卡通亚克力」像素立方体渲染器（零分配绘制）。
 *
 * 材质设计：
 * - 饱满高饱和实心亚克力内核（不发虚、不透底），将真实应用图标 4×4 像素图案清晰呈现于顶面与各层。
 * - 顶面最强镜面高光 + 锐利对角玻璃反光带 + 左侧面微斜反光条。
 * - 粗亮白色亚克力高光棱边（Y 字前棱）+ 清晰手绘墨线外描边（`#2C1F18`），完美融入卡通纸箱工坊画风。
 */
object AcrylicVoxelCubeRenderer {

    /** 底座参考框复用描边对象，避免高频重绘时每帧堆分配。 */
    private val BASE_STROKE = Stroke(width = 1.8f, join = StrokeJoin.Round)

    /** 单体素卡通墨线复用描边对象，避免 64 体素逐块分配。 */
    private val VOXEL_INK_STROKE = Stroke(width = 1.25f, join = StrokeJoin.Round)

    /** 成型立方体外轮廓复用描边对象。 */
    private val OUTER_INK_STROKE = Stroke(width = 2.6f, cap = StrokeCap.Round, join = StrokeJoin.Round)

    /**
     * 按画家算法严格深度顺序绘制 4×4×4 实心卡通亚克力立方体。
     *
     * 性能优化：
     * - 启用遮挡剔除且整体不透明、非 X 光透视时，跳过被 `(+1, +1, +1)` 等轴测正前方已落位体素完全遮挡的内部体素，
     *   在不改变任何可见像素的前提下减少约 42% 的体素绘制量。
     * - 在 3 个及以上并发工位的紧凑视图下可启用 [compactDetail]，保留三面立体着色与成型外墨线，
     *   省略亚像素级内棱线、反光带与逐块描边，大幅降低高并发时的 Canvas 绘制指令数。
     *
     * @param drawScope Canvas 绘制作用域。
     * @param state 立方体体素状态。
     * @param originX 立方体底面后角 `(0,0,0)` 的屏幕投影 X。
     * @param originY 立方体底面后角 `(0,0,0)` 的屏幕投影 Y。
     * @param voxelUnit 单个体素等轴测边长（像素）。
     * @param scratch 零分配绘制缓冲区。
     * @param drawFloorShadow 是否绘制地面投射阴影与底座参考框。
     * @param alphaScale 全局透明度缩放（`0f..1f`）。
     * @param xrayLayerHighlight X 光质检扫描高度（`<0f` 关闭，`0f..4f` 表示从底层到顶层逐层扫过）。
     * @param xrayCorrupted X 光质检是否检测到损坏（为 `true` 时高层触发珊瑚红警示脉冲）。
     * @param compactDetail 是否启用多工位紧凑绘制模式（默认 `false`，保持单/双工位完整细节）。
     * @param cullOccludedVoxels 是否跳过完全遮挡的体素；本地备份舞台关闭剔除以保留原绘制顺序。
     */
    fun drawCube(
        drawScope: DrawScope,
        state: AcrylicVoxelCubeState,
        originX: Float,
        originY: Float,
        voxelUnit: Float,
        scratch: IsoDrawScratch,
        drawFloorShadow: Boolean = true,
        alphaScale: Float = 1f,
        xrayLayerHighlight: Float = -1f,
        xrayCorrupted: Boolean = false,
        compactDetail: Boolean = false,
        cullOccludedVoxels: Boolean = true
    ) {
        if (alphaScale <= 0.01f) return
        val dim = AcrylicVoxelCubeState.GRID_DIM
        val canCullOccluded = cullOccludedVoxels && alphaScale >= 0.95f && xrayLayerHighlight < 0f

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
            // 计算 X 光逐层扫描对当前层颜色的调制色（零额外对象分配）。
            val layerTint = if (xrayLayerHighlight >= 0f) {
                val dist = xrayLayerHighlight - z.toFloat()
                when {
                    xrayCorrupted && z >= 2 && dist > 0f -> CrateColors.DangerRed
                    dist in -0.25f..0.75f -> CrateColors.LaserCyan
                    dist > 0.75f -> CrateColors.AcrylicMint
                    else -> Color.Unspecified
                }
            } else {
                Color.Unspecified
            }

            for (x in 0 until dim) {
                for (y in 0 until dim) {
                    val idx = z * 16 + y * 4 + x
                    if (!state.landed[idx]) continue
                    // 等轴测视角下 (x+1, y+1, z+1) 与 (x, y, z) 投影中心重合；完全成形且不透明时内部体素完全不可见。
                    if (canCullOccluded && state.popProgress[idx] >= 0.99f &&
                        x < dim - 1 && y < dim - 1 && z < dim - 1
                    ) {
                        val frontIdx = (z + 1) * 16 + (y + 1) * 4 + (x + 1)
                        if (state.landed[frontIdx] && state.popProgress[frontIdx] >= 0.99f) continue
                    }

                    val pop = IsometricMath.easeOutBack(state.popProgress[idx], overshoot = 1.85f)
                        .coerceIn(0.18f, 1.15f)
                    val voxelColor = if (layerTint != Color.Unspecified) {
                        blendXrayTint(state.colors[idx], layerTint, if (xrayCorrupted && z >= 2) 0.62f else 0.45f)
                    } else {
                        state.colors[idx]
                    }
                    drawSolidCartoonAcrylicVoxel(
                        drawScope = drawScope,
                        gx = x.toFloat(),
                        gy = y.toFloat(),
                        gz = z.toFloat(),
                        scale = pop,
                        baseColor = voxelColor,
                        originX = originX,
                        originY = originY,
                        voxelUnit = voxelUnit,
                        scratch = scratch,
                        alphaScale = alphaScale,
                        compactDetail = compactDetail
                    )
                }
            }
        }

        // 当立方体基本成型时，勾勒外圈手绘墨线轮廓与整体玻璃高光框，强化厚实卡通质感。
        if (state.landedCount >= 48) {
            drawAssembledOuterInkOutline(
                drawScope = drawScope,
                originX = originX,
                originY = originY,
                voxelUnit = voxelUnit,
                scratch = scratch,
                alphaScale = alphaScale * ((state.landedCount - 48) / 16f).coerceIn(0.25f, 1f)
            )
        }
    }

    /**
     * 将体素基础色与 X 光校验光晕色线性混合，用于在质检门架内凸显逐层 BLAKE3 校验进度。
     *
     * @param base 体素原始图标色。
     * @param tint X 光青色/通过薄荷绿/损坏警示红。
     * @param ratio 混合权重（`0f..1f`）。
     * @return 混合后的体素颜色。
     */
    private fun blendXrayTint(base: Color, tint: Color, ratio: Float): Color {
        val t = ratio.coerceIn(0f, 1f)
        val inv = 1f - t
        return Color(
            red = base.red * inv + tint.red * t,
            green = base.green * inv + tint.green * t,
            blue = base.blue * inv + tint.blue * t,
            alpha = base.alpha
        )
    }

    /**
     * 绘制左下角工坊底座的等轴测投影阴影与 4×4 组装定位框。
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
        val pad = 0.28f

        val shadowPath = scratch.pathC
        shadowPath.reset()
        IsometricMath.project(-pad, -pad, 0f, originX + 5f, originY + 7f, voxelUnit, voxelUnit, scratch.pt)
        shadowPath.moveTo(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(d + pad, -pad, 0f, originX + 5f, originY + 7f, voxelUnit, voxelUnit, scratch.pt)
        shadowPath.lineTo(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(d + pad, d + pad, 0f, originX + 5f, originY + 7f, voxelUnit, voxelUnit, scratch.pt)
        shadowPath.lineTo(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(-pad, d + pad, 0f, originX + 5f, originY + 7f, voxelUnit, voxelUnit, scratch.pt)
        shadowPath.lineTo(scratch.pt[0], scratch.pt[1])
        shadowPath.close()

        val shadowAlpha = (0.10f + 0.18f * fillRatio) * alphaScale
        drawScope.drawPath(
            path = shadowPath,
            color = CrateColors.InkOutline.copy(alpha = shadowAlpha)
        )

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
            color = CrateColors.KraftPaperDeep.copy(alpha = 0.65f * alphaScale)
        )
        drawScope.drawPath(
            path = basePath,
            color = CrateColors.InkOutline.copy(alpha = 0.45f * alphaScale),
            style = BASE_STROKE
        )
    }

    /**
     * 绘制单个厚实卡通亚克力体素块（饱满不透明核心 + 顶面玻璃高光 + 亮白棱边 + 墨线描边）。
     *
     * 当 [compactDetail] 为 `true` 时，仅绘制左、右、顶三个着色面，省去小尺寸工位中不可分辨的微反光与逐块描边。
     */
    private fun drawSolidCartoonAcrylicVoxel(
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
        alphaScale: Float,
        compactDetail: Boolean = false
    ) {
        val half = 0.485f * scale
        val cx = gx + 0.5f
        val cy = gy + 0.5f
        val cz = gz + 0.5f

        val x0 = cx - half
        val x1 = cx + half
        val y0 = cy - half
        val y1 = cy + half
        val z0 = cz - half
        val z1 = cz + half

        val c = scratch.corners
        projectCorner(x0, y0, z1, originX, originY, voxelUnit, c, 0)
        projectCorner(x1, y0, z1, originX, originY, voxelUnit, c, 2)
        projectCorner(x1, y1, z1, originX, originY, voxelUnit, c, 4)
        projectCorner(x0, y1, z1, originX, originY, voxelUnit, c, 6)
        projectCorner(x1, y0, z0, originX, originY, voxelUnit, c, 8)
        projectCorner(x1, y1, z0, originX, originY, voxelUnit, c, 10)
        projectCorner(x0, y1, z0, originX, originY, voxelUnit, c, 12)

        // 1. 左侧面（朝向左前）：饱满高饱和实心中调。
        val leftFaceColor = IsometricMath.lighten(baseColor, 0.04f, alpha = 0.96f * alphaScale)
        val path = scratch.pathA
        path.reset()
        path.moveTo(c[2], c[3])
        path.lineTo(c[4], c[5])
        path.lineTo(c[10], c[11])
        path.lineTo(c[8], c[9])
        path.close()
        drawScope.drawPath(path = path, color = leftFaceColor)

        if (!compactDetail) {
            // 左侧面玻璃光泽斜带（严格在左侧面四角内线性插值）。
            val leftSheen = scratch.pathB
            leftSheen.reset()
            leftSheen.moveTo(c[2], c[3])
            leftSheen.lineTo(c[2] + (c[4] - c[2]) * 0.5f, c[3] + (c[5] - c[3]) * 0.5f)
            leftSheen.lineTo(c[8] + (c[10] - c[8]) * 0.5f, c[9] + (c[11] - c[9]) * 0.5f)
            leftSheen.lineTo(c[8], c[9])
            leftSheen.close()
            drawScope.drawPath(
                path = leftSheen,
                color = Color.White.copy(alpha = 0.16f * alphaScale)
            )
        }

        // 2. 右侧面（朝向右前）：厚实深调阴影面。
        val rightFaceColor = IsometricMath.darken(baseColor, 0.24f, alpha = 0.98f * alphaScale)
        path.reset()
        path.moveTo(c[4], c[5])
        path.lineTo(c[6], c[7])
        path.lineTo(c[12], c[13])
        path.lineTo(c[10], c[11])
        path.close()
        drawScope.drawPath(path = path, color = rightFaceColor)

        // 3. 顶面：明亮通透的卡通亚克力高光面。
        val topFaceColor = IsometricMath.lighten(baseColor, 0.30f, alpha = 0.98f * alphaScale)
        path.reset()
        path.moveTo(c[0], c[1])
        path.lineTo(c[2], c[3])
        path.lineTo(c[4], c[5])
        path.lineTo(c[6], c[7])
        path.close()
        drawScope.drawPath(path = path, color = topFaceColor)

        if (compactDetail) return

        // 4. 顶面锐利对角镜面反光三角（严格沿顶面两条邻边线性插值，绝不越出体素边界）。
        val sheenPath = scratch.pathB
        sheenPath.reset()
        sheenPath.moveTo(c[0], c[1])
        sheenPath.lineTo(c[0] + (c[2] - c[0]) * 0.58f, c[1] + (c[3] - c[1]) * 0.58f)
        sheenPath.lineTo(c[0] + (c[6] - c[0]) * 0.58f, c[1] + (c[7] - c[1]) * 0.58f)
        sheenPath.close()
        drawScope.drawPath(
            path = sheenPath,
            color = Color.White.copy(alpha = 0.52f * alphaScale)
        )

        // 5. 厚实亮白亚克力内棱边高光（Y 字前棱）。
        val rimHighlight = Color.White.copy(alpha = 0.72f * alphaScale)
        drawScope.drawLine(
            color = rimHighlight,
            start = Offset(c[2], c[3]),
            end = Offset(c[4], c[5]),
            strokeWidth = 1.45f,
            cap = StrokeCap.Round
        )
        drawScope.drawLine(
            color = rimHighlight,
            start = Offset(c[4], c[5]),
            end = Offset(c[6], c[7]),
            strokeWidth = 1.45f,
            cap = StrokeCap.Round
        )
        drawScope.drawLine(
            color = Color.White.copy(alpha = 0.54f * alphaScale),
            start = Offset(c[4], c[5]),
            end = Offset(c[10], c[11]),
            strokeWidth = 1.3f,
            cap = StrokeCap.Round
        )

        // 6. 清晰卡通墨线外轮廓（柔和墨色，保留每块像素颗粒边界）。
        val inkEdge = CrateColors.InkOutline.copy(alpha = 0.55f * alphaScale)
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
            color = inkEdge,
            style = VOXEL_INK_STROKE
        )
    }

    /**
     * 为已基本成型的 4×4×4 立方体勾勒厚实的卡通外六边形墨线描边。
     */
    private fun drawAssembledOuterInkOutline(
        drawScope: DrawScope,
        originX: Float,
        originY: Float,
        voxelUnit: Float,
        scratch: IsoDrawScratch,
        alphaScale: Float
    ) {
        val d = AcrylicVoxelCubeState.GRID_DIM.toFloat()
        val c = scratch.corners
        projectCorner(0f, 0f, d, originX, originY, voxelUnit, c, 0)
        projectCorner(d, 0f, d, originX, originY, voxelUnit, c, 2)
        projectCorner(d, 0f, 0f, originX, originY, voxelUnit, c, 4)
        projectCorner(d, d, 0f, originX, originY, voxelUnit, c, 6)
        projectCorner(0f, d, 0f, originX, originY, voxelUnit, c, 8)
        projectCorner(0f, d, d, originX, originY, voxelUnit, c, 10)

        val outline = scratch.pathC
        outline.reset()
        outline.moveTo(c[0], c[1])
        outline.lineTo(c[2], c[3])
        outline.lineTo(c[4], c[5])
        outline.lineTo(c[6], c[7])
        outline.lineTo(c[8], c[9])
        outline.lineTo(c[10], c[11])
        outline.close()

        drawScope.drawPath(
            path = outline,
            color = CrateColors.InkOutline.copy(alpha = 0.88f * alphaScale),
            style = OUTER_INK_STROKE
        )
    }

    /**
     * 将单个 3D 顶点投影写入 [corners] 数组的指定偏移。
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
