package io.cratebackup.app.ui.animation

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import kotlin.math.PI
import kotlin.math.sin

/**
 * 使用 `Modifier.drawWithCache` 缓存工坊静态背景（自动适配「卡通纸箱工坊」暖牛皮纸与
 * 「Material Design 3」浅/深色表面色），仅在尺寸或主题颜色变化时重建 Brush 与 Path。
 *
 * @param wallTop 上半部墙面起始色。
 * @param wallBottom 上半部墙面底部色。
 * @param floorBottom 下半部地面渐变终色。
 * @param gridColor 细网格线颜色。
 * @param horizonColor 地平线颜色。
 * @param vignetteColor 四周柔和暗角色。
 * @return 挂载静态背景缓存层的 [Modifier]。
 */
private fun Modifier.workshopStaticBackdrop(
    wallTop: Color,
    wallBottom: Color,
    floorBottom: Color,
    gridColor: Color,
    horizonColor: Color,
    vignetteColor: Color
): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val horizonY = h * 0.62f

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
        val gridStep = 32f
        var x = gridStep
        while (x < w) {
            moveTo(x, 0f)
            lineTo(x, h)
            x += gridStep
        }
        var y = gridStep
        while (y < h) {
            moveTo(0f, y)
            lineTo(w, y)
            y += gridStep
        }
    }
    val gridStroke = Stroke(width = 1f)

    val vignetteBrush = Brush.radialGradient(
        colors = listOf(Color.Transparent, vignetteColor),
        center = Offset(w * 0.5f, h * 0.45f),
        radius = maxOf(w, h) * 0.75f
    )

    onDrawBehind {
        drawRect(brush = wallBrush, topLeft = Offset.Zero, size = Size(w, horizonY))
        drawRect(brush = floorBrush, topLeft = Offset(0f, horizonY), size = Size(w, h - horizonY))
        drawPath(path = gridPath, color = gridColor, style = gridStroke)
        drawLine(
            color = horizonColor,
            start = Offset(0f, horizonY),
            end = Offset(w, horizonY),
            strokeWidth = 1.6f
        )
        drawRect(brush = vignetteBrush)
    }
}

/**
 * 双向（正向打包 / 反向拆箱恢复）解耦连续 2.5D 工坊舞台。
 *
 * 核心特性：
 * - 顶部居中实时渲染 **4×4 真实应用图标像素矩阵**（打包时激光切割逐格剥离，恢复时由下向上拼图还原）。
 * - 左下角渲染 **45° 等轴测 4×4×4 厚实卡通亚克力立方体**（饱满不透明核心 + 高光棱边 + 墨线外描边）。
 * - 右下角渲染 **卡通瓦楞纸箱 + 传送带**（四折耳、封箱胶带、BLAKE3 印章、果冻挤压、无缝新箱重叠滑入）。
 * - 通过 [ChoreographyQueueState] 实现与后端极限速度完全解耦的平滑动态倍速队列（`1.0x..2.4x`），
 *   并在静止收敛后自动暂停 `withFrameNanos` 循环实现零空闲唤醒功耗。
 *
 * @param direction 舞台运行方向（[ChoreographyDirection.BACKUP] 或 [ChoreographyDirection.RESTORE]）。
 * @param items 本批次待编排的全部视觉任务项。
 * @param completedKeys 后端已完成的任务键集合。
 * @param failedKeys 后端已失败的任务键集合，用于推进编排队列避免卡死在扫描阶段。
 * @param liveChunkIndex 后端实时切片进度（`0..64`）。
 * @param liveActiveKey 后端当前正在处理的任务键。
 * @param isEngineFinished 后端是否已全部完成。
 * @param skipAnimation 是否触发「跳过动画」直接进入终态。
 * @param statusMessage 外部状态补充文案。
 * @param onVisualStateChanged 视觉活跃项键、已完成数量与视觉是否全部结束的回调。
 * @param modifier 外部布局修饰符。
 */
@Composable
fun BackupStageCanvas(
    direction: ChoreographyDirection,
    items: List<ChoreographyItem>,
    completedKeys: Set<String>,
    failedKeys: Set<String> = emptySet(),
    liveChunkIndex: Int,
    liveActiveKey: String?,
    isEngineFinished: Boolean,
    skipAnimation: Boolean,
    statusMessage: String,
    onVisualStateChanged: (activeKey: String?, visuallyCompleted: Int, isVisuallyFinished: Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val latestItems by rememberUpdatedState(items)
    val latestCompleted by rememberUpdatedState(completedKeys)
    val latestFailed by rememberUpdatedState(failedKeys)
    val latestChunk by rememberUpdatedState(liveChunkIndex)
    val latestLiveKey by rememberUpdatedState(liveActiveKey)
    val latestEngineDone by rememberUpdatedState(isEngineFinished)
    val latestSkip by rememberUpdatedState(skipAnimation)
    val latestCallback by rememberUpdatedState(onVisualStateChanged)

    val queue = remember(direction) { ChoreographyQueueState(direction) }
    val scratch = remember { IsoDrawScratch() }
    var frameTick by remember { mutableIntStateOf(0) }

    // 仅在队列活跃或尚未收敛时运行 withFrameNanos，完成后自动退出实现零空闲唤醒。
    LaunchedEffect(
        direction,
        items.size,
        completedKeys.size,
        failedKeys.size,
        liveChunkIndex,
        isEngineFinished,
        skipAnimation
    ) {
        queue.step(
            dtSec = 0f,
            items = latestItems,
            completedKeys = latestCompleted,
            failedKeys = latestFailed,
            liveChunkIndex = latestChunk,
            liveActiveKey = latestLiveKey,
            isEngineFinished = latestEngineDone,
            skipRequested = latestSkip
        )
        latestCallback(
            queue.currentVisualKey(latestItems),
            queue.visuallyCompletedCount,
            queue.phase == ChoreographyPhase.ALL_DONE
        )
        frameTick++

        if (queue.isSettled()) return@LaunchedEffect

        var lastNanos = 0L
        var lastReportedKey: String? = null
        var lastReportedCount = -1
        var lastReportedDone = false

        while (true) {
            withFrameNanos { frameNanos ->
                if (lastNanos != 0L) {
                    val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    queue.step(
                        dtSec = dt,
                        items = latestItems,
                        completedKeys = latestCompleted,
                        failedKeys = latestFailed,
                        liveChunkIndex = latestChunk,
                        liveActiveKey = latestLiveKey,
                        isEngineFinished = latestEngineDone,
                        skipRequested = latestSkip
                    )
                    frameTick++

                    val vKey = queue.currentVisualKey(latestItems)
                    val vCount = queue.visuallyCompletedCount
                    val vDone = queue.phase == ChoreographyPhase.ALL_DONE
                    if (vKey != lastReportedKey || vCount != lastReportedCount || vDone != lastReportedDone) {
                        lastReportedKey = vKey
                        lastReportedCount = vCount
                        lastReportedDone = vDone
                        latestCallback(vKey, vCount, vDone)
                    }
                }
                lastNanos = frameNanos
            }
            if (queue.isSettled()) break
        }
    }

    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val colorScheme = MaterialTheme.colorScheme
    val wallTop = if (isMd3) colorScheme.surfaceContainerLow else CrateColors.KraftPaperSurface
    val wallBottom = if (isMd3) colorScheme.surfaceContainer else CrateColors.KraftPaperLight
    val floorBottom = if (isMd3) colorScheme.surfaceContainerHigh else CrateColors.KraftPaperDeep.copy(alpha = 0.72f)
    val gridColor = if (isMd3) colorScheme.outlineVariant.copy(alpha = 0.24f) else CrateColors.CardboardDark.copy(alpha = 0.08f)
    val horizonColor = if (isMd3) colorScheme.outlineVariant.copy(alpha = 0.45f) else CrateColors.CardboardDark.copy(alpha = 0.22f)
    val vignetteColor = if (isMd3) colorScheme.scrim.copy(alpha = 0.06f) else CrateColors.CardboardDark.copy(alpha = 0.09f)

    val stageShape = RoundedCornerShape(24.dp)
    Box(
        modifier = modifier
            .clip(stageShape)
            .workshopStaticBackdrop(
                wallTop = wallTop,
                wallBottom = wallBottom,
                floorBottom = floorBottom,
                gridColor = gridColor,
                horizonColor = horizonColor,
                vignetteColor = vignetteColor
            )
            .then(
                if (isMd3) {
                    Modifier.border(1.dp, colorScheme.outlineVariant.copy(alpha = 0.6f), stageShape)
                } else {
                    Modifier.border(2.dp, CrateColors.InkOutline, stageShape)
                }
            )
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val tickUnused = frameTick
            if (tickUnused < 0) return@Canvas

            val w = size.width
            val h = size.height
            val phase = queue.phase
            val phaseT = queue.phaseT

            // 1. 活跃阶段漂浮暖光星尘。
            if (phase != ChoreographyPhase.IDLE && phase != ChoreographyPhase.ALL_DONE) {
                drawFloatingSparkles(this, queue.elapsedSec)
            }

            // 2. 顶部居中 4×4 真实应用图标像素切片网格与扫描光束。
            val showIconGrid = phase == ChoreographyPhase.BACKUP_SLICE ||
                phase == ChoreographyPhase.RESTORE_RECONSTRUCT ||
                (direction == ChoreographyDirection.RESTORE && phase == ChoreographyPhase.ALL_DONE)
            if (showIconGrid) {
                drawLiveIconPixelGrid(
                    drawScope = this,
                    cellColors = queue.iconCellColors,
                    cellAlpha = queue.iconCellAlpha,
                    elapsedSec = queue.elapsedSec,
                    isLaserActive = phase == ChoreographyPhase.BACKUP_SLICE ||
                        phase == ChoreographyPhase.RESTORE_RECONSTRUCT
                )
            }

            // 关键几何定位：左下角亚克力立方体 & 右下角传送带纸箱。
            val voxelUnit = (minOf(w, h) * 0.058f).coerceIn(10f, 24f)
            val cubeOriginX = w * 0.25f
            val cubeOriginY = h * 0.74f

            val boxUnit = (minOf(w, h) * 0.145f).coerceIn(22f, 56f)
            val baseBoxX = w * 0.70f
            val baseBoxY = h * 0.68f
            val beltY = baseBoxY + boxUnit * 1.92f

            // 3. 底部卡通传送带。
            CartoonCardboardBoxRenderer.drawConveyorBelt(
                drawScope = this,
                beltLeft = w * 0.44f,
                beltRight = w * 0.96f,
                beltCenterY = beltY,
                beltHeight = boxUnit * 0.44f,
                scrollOffsetPx = queue.beltScrollPx
            )

            // 4. 计算主纸箱姿态（覆盖正向打包与反向拆箱全阶段）。
            val impactWave = if (queue.boxImpactT in 0.001f..0.999f) {
                IsometricMath.dampedBounceWave(queue.boxImpactT)
            } else {
                0f
            }
            val scaleX = 1f + impactWave * 0.16f
            val scaleY = 1f - impactWave * 0.16f

            val mainBoxPose = computeMainBoxPose(
                direction = direction,
                phase = phase,
                phaseT = phaseT,
                baseBoxX = baseBoxX,
                baseBoxY = baseBoxY,
                stageWidth = w,
                boxUnit = boxUnit,
                scaleX = scaleX,
                scaleY = scaleY,
                elapsedSec = queue.elapsedSec
            )

            // 5. 无缝纸箱重叠交接：发运/换箱阶段后半程，下一只纸箱已提前从左侧滑入。
            val hasNextItem = queue.currentIndex + 1 < latestItems.size
            if (hasNextItem && (phase == ChoreographyPhase.BACKUP_DISPATCH || phase == ChoreographyPhase.RESTORE_HANDOFF) && phaseT > 0.35f) {
                val enterT = IsometricMath.easeOutBack(((phaseT - 0.35f) / 0.65f).coerceIn(0f, 1f), 1.1f)
                val nextSealed = direction == ChoreographyDirection.RESTORE
                val incomingPose = CardboardBoxPose(
                    originX = baseBoxX - (1f - enterT) * w * 0.42f,
                    originY = baseBoxY,
                    boxUnit = boxUnit,
                    backFlapsClose = if (nextSealed) 1f else 0f,
                    frontFlapsClose = if (nextSealed) 1f else 0f,
                    tapeProgress = if (nextSealed) 1f else 0f,
                    stampProgress = if (nextSealed) 1f else 0f,
                    mood = if (nextSealed) BoxMood.SEALED_WINK else BoxMood.IDLE
                )
                CartoonCardboardBoxRenderer.drawBoxBackLayer(this, incomingPose, scratch)
                CartoonCardboardBoxRenderer.drawBoxFrontLayer(this, incomingPose, scratch)
            }

            // 6. 绘制主纸箱后层（内腔 + 后折耳）。
            CartoonCardboardBoxRenderer.drawBoxBackLayer(this, mainBoxPose, scratch)

            // 7. 绘制 4×4×4 厚实卡通亚克力立方体。
            when (phase) {
                ChoreographyPhase.BACKUP_PACK_LEAP -> {
                    val t = IsometricMath.easeInOutCubic((phaseT / 0.78f).coerceIn(0f, 1f))
                    val startPt = Offset(cubeOriginX, cubeOriginY)
                    val endPt = Offset(baseBoxX, baseBoxY - boxUnit * 0.12f)
                    val ctrlPt = Offset((startPt.x + endPt.x) * 0.5f, minOf(startPt.y, endPt.y) - h * 0.46f)
                    val flyPos = IsometricMath.evalQuadraticBezier(startPt, ctrlPt, endPt, t)
                    val flyScale = 1f - 0.22f * t
                    val alpha = if (t >= 0.96f) 0f else 1f
                    AcrylicVoxelCubeRenderer.drawCube(
                        drawScope = this,
                        state = queue.cubeState,
                        originX = flyPos.x,
                        originY = flyPos.y,
                        voxelUnit = voxelUnit * flyScale,
                        scratch = scratch,
                        drawFloorShadow = false,
                        alphaScale = alpha
                    )
                }

                ChoreographyPhase.RESTORE_UNBOX_LEAP -> {
                    // 反向拆箱：立方体从纸箱开口跃出，沿高抛物线落到左下角底座！
                    val t = IsometricMath.easeInOutCubic(phaseT)
                    val startPt = Offset(baseBoxX, baseBoxY - boxUnit * 0.10f)
                    val endPt = Offset(cubeOriginX, cubeOriginY)
                    val ctrlPt = Offset((startPt.x + endPt.x) * 0.5f, minOf(startPt.y, endPt.y) - h * 0.46f)
                    val flyPos = IsometricMath.evalQuadraticBezier(startPt, ctrlPt, endPt, t)
                    val flyScale = 0.78f + 0.22f * t
                    AcrylicVoxelCubeRenderer.drawCube(
                        drawScope = this,
                        state = queue.cubeState,
                        originX = flyPos.x,
                        originY = flyPos.y,
                        voxelUnit = voxelUnit * flyScale,
                        scratch = scratch,
                        drawFloorShadow = false,
                        alphaScale = 1f
                    )
                }

                ChoreographyPhase.BACKUP_SLICE,
                ChoreographyPhase.RESTORE_RECONSTRUCT -> {
                    AcrylicVoxelCubeRenderer.drawCube(
                        drawScope = this,
                        state = queue.cubeState,
                        originX = cubeOriginX,
                        originY = cubeOriginY,
                        voxelUnit = voxelUnit,
                        scratch = scratch,
                        drawFloorShadow = true
                    )
                }

                else -> {
                    // 其余阶段保留左下角空底座参考框。
                    AcrylicVoxelCubeRenderer.drawCube(
                        drawScope = this,
                        state = AcrylicVoxelCubeState(),
                        originX = cubeOriginX,
                        originY = cubeOriginY,
                        voxelUnit = voxelUnit,
                        scratch = scratch,
                        drawFloorShadow = true
                    )
                }
            }

            // 8. 绘制主纸箱前层（前壁 + 表情 + 前折耳 + 封箱胶带 + BLAKE3 印章）。
            CartoonCardboardBoxRenderer.drawBoxFrontLayer(this, mainBoxPose, scratch)

            // 9. 最前景绘制双向抛物线亚克力图标切片粒子流。
            queue.sliceSystem.draw(
                drawScope = this,
                cubeOriginX = cubeOriginX,
                cubeOriginY = cubeOriginY,
                voxelUnit = voxelUnit,
                scratch = scratch
            )
        }
    }
}

/**
 * 在舞台顶部居中绘制实时 4×4 真实应用图标像素切片网格与青色激光扫描线。
 */
private fun drawLiveIconPixelGrid(
    drawScope: DrawScope,
    cellColors: Array<Color>,
    cellAlpha: FloatArray,
    elapsedSec: Float,
    isLaserActive: Boolean
) {
    val w = drawScope.size.width
    val h = drawScope.size.height
    val gridSize = (minOf(w, h) * 0.19f).coerceIn(52f, 84f)
    val left = w * 0.50f - gridSize * 0.5f
    val top = h * 0.17f - gridSize * 0.5f
    val pad = 4f
    val cellSize = (gridSize - pad * 5f) / 4f

    // 图标外框圆角纸卡底座。
    drawScope.drawRoundRect(
        color = CrateColors.CreamCard.copy(alpha = 0.92f),
        topLeft = Offset(left - 4f, top - 4f),
        size = Size(gridSize + 8f, gridSize + 8f),
        cornerRadius = CornerRadius(12f, 12f)
    )

    // 4×4 真实图标像素方块。
    for (row in 0 until 4) {
        for (col in 0 until 4) {
            val idx = row * 4 + col
            val cx = left + pad + col * (cellSize + pad)
            val cy = top + pad + row * (cellSize + pad)
            val alpha = cellAlpha[idx].coerceIn(0.08f, 1f)
            val color = cellColors[idx]

            drawScope.drawRoundRect(
                color = color.copy(alpha = alpha),
                topLeft = Offset(cx, cy),
                size = Size(cellSize, cellSize),
                cornerRadius = CornerRadius(3f, 3f)
            )
            // 迷你亚克力高光点。
            if (alpha > 0.45f) {
                drawScope.drawRoundRect(
                    color = Color.White.copy(alpha = 0.35f * alpha),
                    topLeft = Offset(cx + 1.5f, cy + 1.5f),
                    size = Size(cellSize * 0.45f, cellSize * 0.25f),
                    cornerRadius = CornerRadius(1.5f, 1.5f)
                )
            }
        }
    }

    // 清晰手绘墨线外框。
    drawScope.drawRoundRect(
        color = CrateColors.InkOutline,
        topLeft = Offset(left - 4f, top - 4f),
        size = Size(gridSize + 8f, gridSize + 8f),
        cornerRadius = CornerRadius(12f, 12f),
        style = Stroke(width = 2.2f)
    )

    // 活跃扫描/重建时的青色激光切割光束。
    if (isLaserActive) {
        val beamProgress = 0.5f + 0.5f * sin(elapsedSec * 7.5f)
        val beamY = top + gridSize * beamProgress
        drawScope.drawLine(
            color = CrateColors.LaserCyan.copy(alpha = 0.35f),
            start = Offset(left - 10f, beamY),
            end = Offset(left + gridSize + 10f, beamY),
            strokeWidth = 9f,
            cap = StrokeCap.Round
        )
        drawScope.drawLine(
            color = CrateColors.LaserCyan,
            start = Offset(left - 8f, beamY),
            end = Offset(left + gridSize + 8f, beamY),
            strokeWidth = 2.8f,
            cap = StrokeCap.Round
        )
    }
}

/**
 * 根据当前编排方向与阶段计算主纸箱的精确 2.5D 姿态。
 */
private fun computeMainBoxPose(
    direction: ChoreographyDirection,
    phase: ChoreographyPhase,
    phaseT: Float,
    baseBoxX: Float,
    baseBoxY: Float,
    stageWidth: Float,
    boxUnit: Float,
    scaleX: Float,
    scaleY: Float,
    elapsedSec: Float
): CardboardBoxPose {
    val blink = if (phase != ChoreographyPhase.ALL_DONE && elapsedSec % 3.8f > 3.65f) 1f else 0f

    return when (phase) {
        ChoreographyPhase.BACKUP_SLICE -> CardboardBoxPose(
            originX = baseBoxX,
            originY = baseBoxY,
            boxUnit = boxUnit,
            mood = BoxMood.EXCITED_WATCHING,
            blinkAmount = blink
        )

        ChoreographyPhase.BACKUP_PACK_LEAP -> CardboardBoxPose(
            originX = baseBoxX,
            originY = baseBoxY,
            boxUnit = boxUnit,
            scaleX = scaleX,
            scaleY = scaleY,
            mood = BoxMood.CATCH_SQUASH
        )

        ChoreographyPhase.BACKUP_SEAL -> {
            val backFlaps = (phaseT / 0.38f).coerceIn(0f, 1f)
            val frontFlaps = ((phaseT - 0.20f) / 0.38f).coerceIn(0f, 1f)
            val tape = ((phaseT - 0.48f) / 0.30f).coerceIn(0f, 1f)
            val sparkle = if (phaseT in 0.70f..0.95f) {
                sin(((phaseT - 0.70f) / 0.25f) * PI.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            val stamp = ((phaseT - 0.72f) / 0.28f).coerceIn(0f, 1f)
            CardboardBoxPose(
                originX = baseBoxX,
                originY = baseBoxY,
                boxUnit = boxUnit,
                scaleX = scaleX,
                scaleY = scaleY,
                backFlapsClose = backFlaps,
                frontFlapsClose = frontFlaps,
                tapeProgress = tape,
                tapeSparkle = sparkle,
                stampProgress = stamp,
                mood = BoxMood.SEALED_WINK
            )
        }

        ChoreographyPhase.BACKUP_DISPATCH -> {
            val ease = IsometricMath.easeInOutCubic(phaseT)
            CardboardBoxPose(
                originX = baseBoxX + ease * stageWidth * 0.62f,
                originY = baseBoxY,
                boxUnit = boxUnit,
                backFlapsClose = 1f,
                frontFlapsClose = 1f,
                tapeProgress = 1f,
                stampProgress = 1f,
                mood = BoxMood.DISPATCH_ZOOM,
                dispatchSpeedFactor = (1f - ease * 0.4f).coerceIn(0f, 1f)
            )
        }

        ChoreographyPhase.RESTORE_ARRIVE_UNSEAL -> {
            // 前 40% 封箱滑入居中，后 60% 撕开胶带并弹开四片折耳。
            val arriveEase = IsometricMath.easeOutBack((phaseT / 0.40f).coerceIn(0f, 1f), 0.9f)
            val unsealT = ((phaseT - 0.40f) / 0.60f).coerceIn(0f, 1f)
            val tapeRemain = (1f - unsealT * 2.1f).coerceIn(0f, 1f)
            val flapsClose = (1f - ((unsealT - 0.25f) / 0.75f).coerceIn(0f, 1f))
            CardboardBoxPose(
                originX = baseBoxX - (1f - arriveEase) * stageWidth * 0.28f,
                originY = baseBoxY,
                boxUnit = boxUnit,
                backFlapsClose = flapsClose,
                frontFlapsClose = flapsClose,
                tapeProgress = tapeRemain,
                stampProgress = (1f - unsealT).coerceIn(0f, 1f),
                mood = if (unsealT > 0.3f) BoxMood.EXCITED_WATCHING else BoxMood.SEALED_WINK
            )
        }

        ChoreographyPhase.RESTORE_UNBOX_LEAP -> CardboardBoxPose(
            originX = baseBoxX,
            originY = baseBoxY,
            boxUnit = boxUnit,
            scaleX = scaleX,
            scaleY = scaleY,
            mood = BoxMood.CATCH_SQUASH
        )

        ChoreographyPhase.RESTORE_RECONSTRUCT -> CardboardBoxPose(
            originX = baseBoxX,
            originY = baseBoxY,
            boxUnit = boxUnit,
            mood = BoxMood.EXCITED_WATCHING,
            blinkAmount = blink
        )

        ChoreographyPhase.RESTORE_HANDOFF -> {
            val ease = IsometricMath.easeInOutCubic(phaseT)
            CardboardBoxPose(
                originX = baseBoxX + ease * stageWidth * 0.58f,
                originY = baseBoxY,
                boxUnit = boxUnit,
                mood = BoxMood.DISPATCH_ZOOM,
                dispatchSpeedFactor = (1f - ease * 0.5f).coerceIn(0f, 1f)
            )
        }

        ChoreographyPhase.ALL_DONE -> CardboardBoxPose(
            originX = baseBoxX,
            originY = baseBoxY,
            boxUnit = boxUnit,
            backFlapsClose = if (direction == ChoreographyDirection.BACKUP) 1f else 0f,
            frontFlapsClose = if (direction == ChoreographyDirection.BACKUP) 1f else 0f,
            tapeProgress = if (direction == ChoreographyDirection.BACKUP) 1f else 0f,
            stampProgress = if (direction == ChoreographyDirection.BACKUP) 1f else 0f,
            mood = BoxMood.SEALED_WINK
        )

        ChoreographyPhase.IDLE -> CardboardBoxPose(
            originX = baseBoxX,
            originY = baseBoxY,
            boxUnit = boxUnit,
            mood = BoxMood.IDLE
        )
    }
}

/**
 * 绘制活跃打包/恢复期间漂浮的暖光星尘。
 */
private fun drawFloatingSparkles(drawScope: DrawScope, elapsedSec: Float) {
    val w = drawScope.size.width
    val h = drawScope.size.height
    for (i in 0 until 5) {
        val fx = w * (0.14f + i * 0.19f)
        val fy = h * (0.24f + ((i * 37) % 30) / 100f) + sin(elapsedSec * 1.4f + i) * 5f
        drawScope.drawCircle(
            color = CrateColors.TapeAmber.copy(alpha = 0.22f),
            radius = 3.5f + (i % 2) * 1.5f,
            center = Offset(fx, fy)
        )
    }
}
