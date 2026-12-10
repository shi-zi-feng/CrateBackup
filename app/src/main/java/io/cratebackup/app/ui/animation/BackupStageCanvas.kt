package io.cratebackup.app.ui.animation

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.extended.ExtendedAnimationVisualProvider
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 使用 `Modifier.drawWithCache` 缓存工坊静态背景（全面适配 卡通浅/深、MD3浅/深 四态主题），
 * 仅在舞台尺寸或主题颜色变化时重建 Brush 与 Path，彻底避免逐帧堆分配。
 *
 * @param wallTop 上半部墙面起始色。
 * @param wallBottom 上半部墙面底部色。
 * @param floorBottom 下半部地面渐变终色。
 * @param gridColor 细网格线颜色。
 * @param horizonColor 地平线颜色。
 * @param beamColor 顶部工业桁架横梁装饰色。
 * @param vignetteColor 四周柔和暗角色。
 * @return 挂载静态背景缓存层的 [Modifier]。
 */
private fun Modifier.workshopStaticBackdrop(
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
    val horizonY = h * 0.64f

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

    // 顶部轻量化工业厂房横梁轮廓，营造流水线工坊纵深感。
    val beamY = h * 0.08f
    val beamPath = Path().apply {
        moveTo(0f, beamY)
        lineTo(w, beamY)
        var bx = 28f
        while (bx < w) {
            moveTo(bx, 0f)
            lineTo(bx + 18f, beamY)
            bx += 56f
        }
    }
    val beamStroke = Stroke(width = 1.6f)

    val vignetteBrush = Brush.radialGradient(
        colors = listOf(Color.Transparent, vignetteColor),
        center = Offset(w * 0.5f, h * 0.45f),
        radius = maxOf(w, h) * 0.78f
    )

    onDrawBehind {
        drawRect(brush = wallBrush, topLeft = Offset.Zero, size = Size(w, horizonY))
        drawRect(brush = floorBrush, topLeft = Offset(0f, horizonY), size = Size(w, h - horizonY))
        drawPath(path = gridPath, color = gridColor, style = gridStroke)
        drawPath(path = beamPath, color = beamColor, style = beamStroke)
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
 * 三模式合一（正向打包 / 反向拆箱恢复 / BLAKE3 X 光质检）2.5D 多工位流水线工厂舞台。
 *
 * 核心视觉与工程特性：
 * - **多工位同屏流水线**：左侧专属区域保留 4×4×4 亚克力立方体底座，右侧统一承载纸箱队列顺序——
 *   主工位纸箱位于中右、下一只待命纸箱静止排队于右侧候场位，交接时旧箱向右上方平滑出库、候场箱自右侧平滑向左滑入主工位。
 * - **大小应用双轨并行**：打包模式下，`>=100MB` 大应用走主线重型工位（4×4 图标切片 -> 4×4×4 亚克力立方体 -> 跃入封箱），
 *   `<100MB` 小应用走上方「并行快车道」（最多 3 只迷你纸箱同步封箱滑出）。
 * - **BLAKE3 X 光质检模式**：纸箱穿过蓝青色 X 光扫描门架，壳体半透明透视内部体素逐层校验，
 *   通过盖绿色 `✓` 章沿主线滑出，损坏盖红色 `✕` 警示章并沿分流坡道标记出库。
 * - **零逐帧分配与零空闲功耗**：复用 `drawWithCache`、`IsoDrawScratch` 与预分配空立方体状态，
 *   在 [ChoreographyQueueState.isSettled] 收敛后自动退出 `withFrameNanos` 帧循环。
 *
 * @param direction 舞台运行方向（[ChoreographyDirection.BACKUP]、[ChoreographyDirection.RESTORE] 或 [ChoreographyDirection.VERIFY]）。
 * @param items 本批次待编排的全部视觉任务项。
 * @param completedKeys 后端已完成的任务键集合（质检模式下表示校验通过集合）。
 * @param failedKeys 后端已失败的任务键集合（质检模式下表示损坏归档集合）。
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
    val emptyCubeState = remember { AcrylicVoxelCubeState() }
    val previewClipPath = remember { Path() }
    val playBadgePath = remember { Path() }
    var frameTick by remember { mutableIntStateOf(0) }
    var activeExtendedBadge by remember { mutableStateOf<String?>(null) }

    // 统计所有视觉项当前可用的模糊帧总数，确保后台异步采样或解压出媒体后立刻唤醒舞台同步刷新。
    val totalVisualFrameCount = remember(items) {
        var count = 0
        for (i in items.indices) {
            count += items[i].visualFrames.size
        }
        count
    }

    // 仅在队列活跃或尚未收敛时运行 withFrameNanos，完成后自动退出实现零空闲唤醒。
    LaunchedEffect(
        direction,
        items.size,
        totalVisualFrameCount,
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
        activeExtendedBadge = buildExtendedStageBadge(queue)
        frameTick++

        if (queue.isSettled()) return@LaunchedEffect

        var lastNanos = 0L
        var lastReportedKey: String? = null
        var lastReportedCount = -1
        var lastReportedDone = false
        var lastReportedBadge = activeExtendedBadge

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

                    // 仅在扩展类别或轮换帧序号变化时更新角标文案，避免 60/120fps 触发外层重组。
                    val nextBadge = buildExtendedStageBadge(queue)
                    if (nextBadge != lastReportedBadge) {
                        lastReportedBadge = nextBadge
                        activeExtendedBadge = nextBadge
                    }
                }
                lastNanos = frameNanos
            }
            if (queue.isSettled()) break
        }
    }

    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val colorScheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current

    // 全面适配 卡通浅/卡通深/MD3浅/MD3深 四态主题表面色与对比度。
    val wallTop = colorScheme.surfaceContainerLow
    val wallBottom = colorScheme.surfaceContainer
    val floorBottom = colorScheme.surfaceContainerHigh
    val gridColor = colorScheme.outlineVariant.copy(alpha = if (isMd3) 0.22f else 0.16f)
    val horizonColor = colorScheme.outlineVariant.copy(alpha = 0.50f)
    val beamColor = colorScheme.outlineVariant.copy(alpha = 0.28f)
    val vignetteColor = colorScheme.scrim.copy(alpha = if (isMd3) 0.06f else 0.10f)
    val iconCardBg = colorScheme.surfaceContainerLow
    val iconCardBorder = semantics.borderColor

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
                beamColor = beamColor,
                vignetteColor = vignetteColor
            )
            .then(
                if (isMd3) {
                    Modifier.border(1.dp, colorScheme.outlineVariant.copy(alpha = 0.65f), stageShape)
                } else {
                    Modifier.border(2.dp, semantics.borderColor, stageShape)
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
            val hasFastLane = direction == ChoreographyDirection.BACKUP && queue.hasFastLaneItems

            // 1. 活跃阶段漂浮暖光星尘或质检青光粒子。
            if (phase != ChoreographyPhase.IDLE && phase != ChoreographyPhase.ALL_DONE) {
                drawFloatingSparkles(
                    drawScope = this,
                    elapsedSec = queue.elapsedSec,
                    sparkleColor = if (direction == ChoreographyDirection.VERIFY) {
                        CrateColors.LaserCyan
                    } else {
                        CrateColors.TapeAmber
                    }
                )
            }

            // 2. 正向打包且存在 <100MB 小应用时，在顶部右侧干净空间无轨平滑飘移展示最多 3 只并发迷你纸箱。
            if (hasFastLane) {
                drawParallelFastLaneBoxes(
                    drawScope = this,
                    queue = queue,
                    scratch = scratch
                )
            }

            // 3. 顶部 4×4 真实应用图标像素切片网格与激光扫描光束（打包切片 / 恢复重建阶段显示）。
            val showIconGrid = phase == ChoreographyPhase.BACKUP_SLICE ||
                phase == ChoreographyPhase.RESTORE_RECONSTRUCT ||
                (direction == ChoreographyDirection.RESTORE && phase == ChoreographyPhase.ALL_DONE)
            if (showIconGrid) {
                val iconCenterX = if (hasFastLane) w * 0.24f else w * 0.46f
                drawLiveIconPixelGrid(
                    drawScope = this,
                    centerX = iconCenterX,
                    centerY = h * 0.23f,
                    cellColors = queue.iconCellColors,
                    cellAlpha = queue.iconCellAlpha,
                    elapsedSec = queue.elapsedSec,
                    isLaserActive = phase == ChoreographyPhase.BACKUP_SLICE ||
                        phase == ChoreographyPhase.RESTORE_RECONSTRUCT,
                    cardBg = iconCardBg,
                    cardBorder = iconCardBorder,
                    visualBitmap = queue.currentVisualBitmap,
                    isVideo = queue.currentIsVideo,
                    extendedDataType = queue.currentExtendedType,
                    previewClipPath = previewClipPath,
                    playBadgePath = playBadgePath
                )
            }

            // 关键几何定位：左侧专属 4×4×4 亚克力立方体底座，右侧统一承载主工位与候场排队纸箱。
            val voxelUnit = (minOf(w, h) * 0.054f).coerceIn(9f, 22f)
            val cubeOriginX = w * 0.22f
            val cubeOriginY = h * 0.67f

            val boxUnit = (minOf(w, h) * 0.132f).coerceIn(20f, 50f)
            val baseBoxX = when (direction) {
                ChoreographyDirection.VERIFY -> w * 0.50f
                else -> w * 0.56f
            }
            val baseBoxY = h * 0.62f
            val floorY = baseBoxY + boxUnit * 1.72f
            val waitingX = w * 0.84f
            val waitingBoxUnit = boxUnit * 0.78f
            val waitingY = baseBoxY - boxUnit * 0.06f

            // 4. 质检模式：绘制 BLAKE3 蓝青色 X 光扫描门架后立柱与扫描光幕背层。
            if (direction == ChoreographyDirection.VERIFY) {
                drawXrayPortalBack(
                    drawScope = this,
                    portalCenterX = baseBoxX,
                    beltY = floorY,
                    boxUnit = boxUnit,
                    isScanning = phase == ChoreographyPhase.VERIFY_XRAY_SCAN,
                    isCorruptedAlert = phase == ChoreographyPhase.VERIFY_STAMP_DISPATCH && queue.currentItemCorrupted
                )
            }

            // 5. 右侧候场排队工位：静止预显下一只待入场纸箱（零飘动），交接阶段自右侧平滑向左滑入主工位。
            if (queue.hasNextMainItem && phase != ChoreographyPhase.IDLE && phase != ChoreographyPhase.ALL_DONE) {
                val previewSealed = direction != ChoreographyDirection.BACKUP
                // 非交接阶段保持 0f 完全静止；质检模式等前 42% 盖章结束后再随出库阶段同步左移补位。
                val slideInProgress = when (phase) {
                    ChoreographyPhase.BACKUP_DISPATCH,
                    ChoreographyPhase.RESTORE_HANDOFF -> IsometricMath.easeInOutCubic(phaseT.coerceIn(0f, 1f))

                    ChoreographyPhase.VERIFY_STAMP_DISPATCH -> {
                        val dispatchT = ((phaseT - 0.42f) / 0.58f).coerceIn(0f, 1f)
                        IsometricMath.easeInOutCubic(dispatchT)
                    }

                    else -> 0f
                }
                val incomingX = waitingX + (baseBoxX - waitingX) * slideInProgress
                val incomingY = waitingY + (baseBoxY - waitingY) * slideInProgress
                val incomingUnit = waitingBoxUnit + (boxUnit - waitingBoxUnit) * slideInProgress
                val incomingPose = CardboardBoxPose(
                    originX = incomingX,
                    originY = incomingY,
                    boxUnit = incomingUnit,
                    backFlapsClose = if (previewSealed) 1f else 0f,
                    frontFlapsClose = if (previewSealed) 1f else 0f,
                    tapeProgress = if (previewSealed) 1f else 0f,
                    stampProgress = if (direction == ChoreographyDirection.RESTORE) 1f else 0f,
                    mood = if (previewSealed) BoxMood.SEALED_WINK else BoxMood.IDLE
                )
                CartoonCardboardBoxRenderer.drawStageFloorShadow(
                    drawScope = this,
                    centerX = incomingX,
                    floorY = incomingY + incomingUnit * 1.72f,
                    width = incomingUnit * 4.0f,
                    height = incomingUnit * 0.66f,
                    alphaScale = 0.68f + 0.32f * slideInProgress
                )
                CartoonCardboardBoxRenderer.drawBoxBackLayer(this, incomingPose, scratch)
                CartoonCardboardBoxRenderer.drawBoxFrontLayer(this, incomingPose, scratch)
            }

            // 6. 计算主线纸箱姿态（覆盖打包、恢复、质检全阶段；若为纯快车道小应用批次则仅展示轻态底座）。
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
                waitingX = waitingX,
                waitingY = waitingY,
                waitingBoxUnit = waitingBoxUnit,
                stageWidth = w,
                boxUnit = boxUnit,
                scaleX = scaleX,
                scaleY = scaleY,
                elapsedSec = queue.elapsedSec,
                isCorrupted = queue.currentItemCorrupted,
                xrayScanProgress = queue.xrayScanProgress,
                isFirstMainItem = queue.visuallyCompletedCount == 0
            )

            // 7. 主工位纸箱地面接触阴影（随出库抬升自动柔和衰减，避免离场后地面残留孤立阴影）。
            val liftRatio = ((baseBoxY - mainBoxPose.originY) / (boxUnit * 1.15f)).coerceIn(0f, 1f)
            CartoonCardboardBoxRenderer.drawStageFloorShadow(
                drawScope = this,
                centerX = mainBoxPose.originX,
                floorY = floorY,
                width = mainBoxPose.boxUnit * 4.4f * (1f - liftRatio * 0.18f),
                height = mainBoxPose.boxUnit * 0.72f * (1f - liftRatio * 0.18f),
                alphaScale = (1f - liftRatio * 0.55f).coerceIn(0.25f, 1f)
            )

            // 8. 绘制主纸箱后层（内腔 + 后折耳）。
            CartoonCardboardBoxRenderer.drawBoxBackLayer(this, mainBoxPose, scratch)

            // 10. 绘制 4×4×4 厚实卡通亚克力立方体（打包跃入 / 恢复弹跃 / 质检 X 光箱内透视）。
            when (phase) {
                ChoreographyPhase.BACKUP_PACK_LEAP -> {
                    val t = IsometricMath.easeInOutCubic((phaseT / 0.78f).coerceIn(0f, 1f))
                    val startPt = Offset(cubeOriginX, cubeOriginY)
                    val endPt = Offset(baseBoxX, baseBoxY - boxUnit * 0.12f)
                    val ctrlPt = Offset((startPt.x + endPt.x) * 0.5f, minOf(startPt.y, endPt.y) - h * 0.42f)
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
                    val t = IsometricMath.easeInOutCubic(phaseT)
                    val startPt = Offset(baseBoxX, baseBoxY - boxUnit * 0.10f)
                    val endPt = Offset(cubeOriginX, cubeOriginY)
                    val ctrlPt = Offset((startPt.x + endPt.x) * 0.5f, minOf(startPt.y, endPt.y) - h * 0.42f)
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

                ChoreographyPhase.VERIFY_XRAY_SCAN -> {
                    // X 光透视：将 4×4×4 体素立方体绘制于半透明纸箱内腔，逐层高亮呈现 BLAKE3 校验。
                    AcrylicVoxelCubeRenderer.drawCube(
                        drawScope = this,
                        state = queue.cubeState,
                        originX = mainBoxPose.originX,
                        originY = mainBoxPose.originY + boxUnit * 0.20f,
                        voxelUnit = boxUnit * 0.34f,
                        scratch = scratch,
                        drawFloorShadow = false,
                        alphaScale = 0.94f,
                        xrayLayerHighlight = queue.xrayScanProgress * 4.2f,
                        xrayCorrupted = queue.currentItemCorrupted
                    )
                }

                else -> {
                    // 打包/恢复非组装阶段保留左下角空底座参考框（复用预分配 emptyCubeState，零堆分配）。
                    if (direction != ChoreographyDirection.VERIFY) {
                        AcrylicVoxelCubeRenderer.drawCube(
                            drawScope = this,
                            state = emptyCubeState,
                            originX = cubeOriginX,
                            originY = cubeOriginY,
                            voxelUnit = voxelUnit,
                            scratch = scratch,
                            drawFloorShadow = true
                        )
                    }
                }
            }

            // 11. 绘制主纸箱前层（前壁 + 表情 + 标签 + 前折耳 + 封箱胶带 + 绿色/红色印章）。
            CartoonCardboardBoxRenderer.drawBoxFrontLayer(this, mainBoxPose, scratch)

            // 11. 质检模式：绘制 X 光扫描门架前景立柱、蓝青色水平激光扫描线与顶部状态警示灯。
            if (direction == ChoreographyDirection.VERIFY) {
                drawXrayPortalFront(
                    drawScope = this,
                    portalCenterX = baseBoxX,
                    beltY = floorY,
                    boxUnit = boxUnit,
                    isScanning = phase == ChoreographyPhase.VERIFY_XRAY_SCAN,
                    scanProgress = queue.xrayScanProgress,
                    elapsedSec = queue.elapsedSec,
                    isCorruptedAlert = phase == ChoreographyPhase.VERIFY_STAMP_DISPATCH && queue.currentItemCorrupted
                )
            }

            // 12. 右侧出库尾段：承接上一只已完成主纸箱的离场终点坐标，平滑滑出画布右缘（与候场箱分层不遮挡）。
            if (queue.outgoingBox.active) {
                val outEase = IsometricMath.easeInOutCubic(queue.outgoingBox.progress.coerceIn(0f, 1f))
                val startOutX = baseBoxX + w * 0.28f
                val startOutY = if (queue.outgoingBox.divertDown) {
                    baseBoxY + boxUnit * 0.55f
                } else {
                    baseBoxY - boxUnit * 1.15f
                }
                val outX = startOutX + outEase * w * 0.36f
                val outY = startOutY + if (queue.outgoingBox.divertDown) {
                    outEase * boxUnit * 0.45f
                } else {
                    -outEase * boxUnit * 0.35f
                }
                val outUnit = boxUnit * (0.92f - outEase * 0.10f)
                val outPose = CardboardBoxPose(
                    originX = outX,
                    originY = outY,
                    boxUnit = outUnit,
                    backFlapsClose = if (queue.outgoingBox.sealed) 1f else 0f,
                    frontFlapsClose = if (queue.outgoingBox.sealed) 1f else 0f,
                    tapeProgress = if (queue.outgoingBox.sealed) 1f else 0f,
                    stampProgress = if (queue.outgoingBox.sealed) 1f else 0f,
                    stampIsCorrupted = queue.outgoingBox.stampIsCorrupted,
                    mood = if (queue.outgoingBox.stampIsCorrupted) BoxMood.CORRUPTED_ALERT else BoxMood.DISPATCH_ZOOM,
                    dispatchSpeedFactor = (1f - outEase * 0.6f).coerceIn(0f, 1f)
                )
                CartoonCardboardBoxRenderer.drawStageFloorShadow(
                    drawScope = this,
                    centerX = outX,
                    floorY = floorY,
                    width = outUnit * 3.4f,
                    height = outUnit * 0.56f,
                    alphaScale = ((1f - outEase) * 0.42f).coerceIn(0f, 0.45f)
                )
                CartoonCardboardBoxRenderer.drawBoxBackLayer(this, outPose, scratch)
                CartoonCardboardBoxRenderer.drawBoxFrontLayer(this, outPose, scratch)
            }

            // 13. 最前景绘制双向抛物线亚克力图标切片粒子流。
            queue.sliceSystem.draw(
                drawScope = this,
                cubeOriginX = cubeOriginX,
                cubeOriginY = cubeOriginY,
                voxelUnit = voxelUnit,
                scratch = scratch
            )
        }

        // 扩展数据活跃期间在舞台左上角叠加轻量类别徽标（含模糊缩略图轮换序号，适配四态主题）。
        val badgeText = activeExtendedBadge
        if (badgeText != null) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colorScheme.surfaceContainerHigh.copy(alpha = 0.90f))
                    .border(
                        width = if (isMd3) 1.dp else 1.5.dp,
                        color = if (isMd3) colorScheme.outlineVariant else semantics.borderColor,
                        shape = RoundedCornerShape(12.dp)
                    )
                    .padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                val badgeDotColor = queue.currentExtendedType?.let { type ->
                    Color(ExtendedAnimationVisualProvider.visualSpec(type).primaryColor)
                } ?: CrateColors.LaserCyan
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(badgeDotColor)
                )
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = colorScheme.onSurface,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 11.sp
                    )
                )
            }
        }
    }
}

/**
 * 为当前舞台正在演示的扩展数据项生成左上角轻量提示徽标文案。
 *
 * 仅在打包切片与恢复重建等视觉展示阶段返回文案；普通应用或空闲/完成态返回 `null`。
 *
 * @param queue 2.5D 流水线编排状态机。
 * @return 扩展数据类别徽标文案（多帧模糊缩略图时附带轮换序号），不适用时返回 `null`。
 */
private fun buildExtendedStageBadge(queue: ChoreographyQueueState): String? {
    val extType = queue.currentExtendedType ?: return null
    val activePhase = queue.phase == ChoreographyPhase.BACKUP_SLICE ||
        queue.phase == ChoreographyPhase.BACKUP_PACK_LEAP ||
        queue.phase == ChoreographyPhase.RESTORE_ARRIVE_UNSEAL ||
        queue.phase == ChoreographyPhase.RESTORE_UNBOX_LEAP ||
        queue.phase == ChoreographyPhase.RESTORE_RECONSTRUCT
    if (!activePhase) return null

    val spec = ExtendedAnimationVisualProvider.visualSpec(extType)
    val frameCount = queue.currentVisualFrameCount
    return if (queue.currentVisualBitmap != null && frameCount > 1) {
        "${spec.badgeLabel} · ${queue.currentVisualFrameIndex + 1}/$frameCount"
    } else {
        spec.badgeLabel
    }
}

/**
 * 在舞台顶部右侧干净悬浮空间无轨平滑飘移展示 `<100MB` 小应用并行迷你纸箱（最多 3 只并发）。
 *
 * 不绘制任何高架轨道条或传送带，仅在每只活跃迷你纸箱下方附带柔和悬浮影，避免遮挡顶部图标网格与主工位视野。
 *
 * @param drawScope Canvas 绘制作用域。
 * @param queue 编排状态机（读取预分配 [ChoreographyQueueState.fastLaneSlots]）。
 * @param scratch 零分配绘制缓冲区。
 */
private fun drawParallelFastLaneBoxes(
    drawScope: DrawScope,
    queue: ChoreographyQueueState,
    scratch: IsoDrawScratch
) {
    val w = drawScope.size.width
    val h = drawScope.size.height
    val laneLeft = w * 0.48f
    val laneRight = w * 0.95f
    val laneTop = h * 0.16f
    val laneSpacing = (h * 0.084f).coerceIn(18f, 30f)
    val miniUnit = (minOf(w, h) * 0.044f).coerceIn(8f, 15f)

    for (lane in 0 until ChoreographyQueueState.FAST_LANE_CAPACITY) {
        val slot = queue.fastLaneSlots[lane]
        if (!slot.active) continue

        val p = slot.progress.coerceIn(0f, 1f)
        // 快车道迷你纸箱平稳水平滑行，取消上下正弦晃动保持工坊稳定感。
        val boxX = laneLeft + miniUnit * 1.4f + p * (laneRight - laneLeft - miniUnit * 2.2f)
        val boxY = laneTop + lane * laneSpacing
        val flapClose = ((p - 0.18f) / 0.28f).coerceIn(0f, 1f)
        val tapeProg = ((p - 0.42f) / 0.22f).coerceIn(0f, 1f)
        val stampProg = ((p - 0.62f) / 0.20f).coerceIn(0f, 1f)
        val zoomFactor = ((p - 0.72f) / 0.28f).coerceIn(0f, 1f)

        // 活跃迷你纸箱下方的轻量悬浮接触影（无轨道条）。
        CartoonCardboardBoxRenderer.drawStageFloorShadow(
            drawScope = drawScope,
            centerX = boxX,
            floorY = boxY + miniUnit * 1.65f,
            width = miniUnit * 3.0f,
            height = miniUnit * 0.55f,
            alphaScale = 0.65f
        )

        val miniPose = CardboardBoxPose(
            originX = boxX,
            originY = boxY,
            boxUnit = miniUnit,
            backFlapsClose = flapClose,
            frontFlapsClose = flapClose,
            tapeProgress = tapeProg,
            stampProgress = stampProg,
            stampIsCorrupted = slot.isFailed,
            mood = if (slot.isFailed) BoxMood.CORRUPTED_ALERT else BoxMood.DISPATCH_ZOOM,
            dispatchSpeedFactor = zoomFactor,
            isMiniFastLane = true
        )
        CartoonCardboardBoxRenderer.drawBoxBackLayer(drawScope, miniPose, scratch)
        // 封箱前在迷你纸箱口露出一颗小应用主色亚克力方块。
        if (flapClose < 0.75f) {
            drawScope.drawCircle(
                color = slot.accentColor,
                radius = miniUnit * 0.45f,
                center = Offset(boxX, boxY - miniUnit * 0.85f)
            )
            drawScope.drawCircle(
                color = CrateColors.InkOutline,
                radius = miniUnit * 0.45f,
                center = Offset(boxX, boxY - miniUnit * 0.85f),
                style = Stroke(width = 1.4f)
            )
        }
        CartoonCardboardBoxRenderer.drawBoxFrontLayer(drawScope, miniPose, scratch)
    }
}

/**
 * 绘制 BLAKE3 X 光质检扫描门架的后层立柱与半透明蓝青色扫描光幕。
 *
 * @param drawScope Canvas 绘制作用域。
 * @param portalCenterX 门架中心 X。
 * @param beltY 主传送带中心 Y。
 * @param boxUnit 主纸箱单位尺寸。
 * @param isScanning 当前是否正在扫描纸箱。
 * @param isCorruptedAlert 当前是否触发损坏红灯告警。
 */
private fun drawXrayPortalBack(
    drawScope: DrawScope,
    portalCenterX: Float,
    beltY: Float,
    boxUnit: Float,
    isScanning: Boolean,
    isCorruptedAlert: Boolean
) {
    val halfSpan = boxUnit * 2.15f
    val archTop = beltY - boxUnit * 3.65f
    val archH = beltY - archTop

    // 门架内部柔和 X 光透视光幕（零分配纯色叠加）。
    if (isScanning || isCorruptedAlert) {
        val curtainColor = if (isCorruptedAlert) {
            CrateColors.DangerRed.copy(alpha = 0.14f)
        } else {
            CrateColors.LaserCyan.copy(alpha = 0.14f)
        }
        drawScope.drawRect(
            color = curtainColor,
            topLeft = Offset(portalCenterX - halfSpan + 10f, archTop + 18f),
            size = Size((halfSpan - 10f) * 2f, archH - 22f)
        )
    }

    // 后侧左侧钢架立柱。
    drawScope.drawRoundRect(
        color = CrateColors.ConveyorDark,
        topLeft = Offset(portalCenterX - halfSpan, archTop),
        size = Size(14f, archH),
        cornerRadius = CornerRadius(5f, 5f)
    )
    drawScope.drawRoundRect(
        color = CrateColors.InkOutline,
        topLeft = Offset(portalCenterX - halfSpan, archTop),
        size = Size(14f, archH),
        cornerRadius = CornerRadius(5f, 5f),
        style = Stroke(width = 2.2f)
    )
}

/**
 * 绘制 BLAKE3 X 光质检扫描门架的前层顶梁、右侧立柱、动态水平激光扫频光束与状态警示灯。
 *
 * @param drawScope Canvas 绘制作用域。
 * @param portalCenterX 门架中心 X。
 * @param beltY 主传送带中心 Y。
 * @param boxUnit 主纸箱单位尺寸。
 * @param isScanning 当前是否正在执行 X 光扫描。
 * @param scanProgress 当前扫描进度（`0f..1f`）。
 * @param elapsedSec 舞台累计秒数（用于未完成时的扫描呼吸波动）。
 * @param isCorruptedAlert 当前是否触发损坏红灯告警。
 */
private fun drawXrayPortalFront(
    drawScope: DrawScope,
    portalCenterX: Float,
    beltY: Float,
    boxUnit: Float,
    isScanning: Boolean,
    scanProgress: Float,
    elapsedSec: Float,
    isCorruptedAlert: Boolean
) {
    val halfSpan = boxUnit * 2.15f
    val archTop = beltY - boxUnit * 3.65f
    val archH = beltY - archTop

    // 前侧右侧钢架立柱。
    drawScope.drawRoundRect(
        color = CrateColors.ConveyorMetal,
        topLeft = Offset(portalCenterX + halfSpan - 14f, archTop),
        size = Size(14f, archH),
        cornerRadius = CornerRadius(5f, 5f)
    )
    drawScope.drawRoundRect(
        color = CrateColors.InkOutline,
        topLeft = Offset(portalCenterX + halfSpan - 14f, archTop),
        size = Size(14f, archH),
        cornerRadius = CornerRadius(5f, 5f),
        style = Stroke(width = 2.2f)
    )

    // 顶部扫描门横梁。
    val beamH = 22f
    drawScope.drawRoundRect(
        color = CrateColors.ConveyorDark,
        topLeft = Offset(portalCenterX - halfSpan - 6f, archTop - 4f),
        size = Size(halfSpan * 2f + 12f, beamH),
        cornerRadius = CornerRadius(8f, 8f)
    )
    drawScope.drawRoundRect(
        color = CrateColors.InkOutline,
        topLeft = Offset(portalCenterX - halfSpan - 6f, archTop - 4f),
        size = Size(halfSpan * 2f + 12f, beamH),
        cornerRadius = CornerRadius(8f, 8f),
        style = Stroke(width = 2.4f)
    )

    // 顶部三枚工业状态指示灯（扫描中亮蓝青光，损坏亮警示红光）。
    val lampColor = when {
        isCorruptedAlert -> CrateColors.DangerRed
        isScanning -> CrateColors.LaserCyan
        else -> CrateColors.StampGreen
    }
    for (i in -1..1) {
        val cx = portalCenterX + i * 22f
        val cy = archTop + 7f
        drawScope.drawCircle(
            color = lampColor.copy(alpha = 0.30f),
            radius = 8f,
            center = Offset(cx, cy)
        )
        drawScope.drawCircle(
            color = lampColor,
            radius = 4.2f,
            center = Offset(cx, cy)
        )
    }

    // 动态水平 BLAKE3 X 光激光扫描线（从箱底向上逐层扫过）。
    if (isScanning) {
        val wave = if (scanProgress >= 0.77f && scanProgress < 0.80f) {
            0.5f + 0.35f * sin(elapsedSec * 6.5f)
        } else {
            scanProgress.coerceIn(0f, 1f)
        }
        val scanBottom = beltY - boxUnit * 0.25f
        val scanTop = archTop + beamH + 8f
        val lineY = scanBottom - (scanBottom - scanTop) * wave
        val lineLeft = portalCenterX - halfSpan + 14f
        val lineRight = portalCenterX + halfSpan - 14f

        drawScope.drawLine(
            color = CrateColors.LaserCyan.copy(alpha = 0.38f),
            start = Offset(lineLeft, lineY),
            end = Offset(lineRight, lineY),
            strokeWidth = 10f,
            cap = StrokeCap.Round
        )
        drawScope.drawLine(
            color = CrateColors.LaserCyan,
            start = Offset(lineLeft, lineY),
            end = Offset(lineRight, lineY),
            strokeWidth = 2.8f,
            cap = StrokeCap.Round
        )
    }
}

/**
 * 在舞台顶部绘制实时 4×4 预览框与青色激光扫描线（支持真实应用图标色阵、扩展数据专属色阵与隐私模糊缩略图切片遮罩）。
 *
 * 渲染规则（零逐帧堆分配）：
 * - 当 [visualBitmap] 非空时，在圆角预览框内裁剪绘制隐私模糊缩略图，并在其上叠加 4×4 网格切片遮罩
 *   （已被切走的像素格按 `1f - cellAlpha` 平滑变暗/淡出，并绘制轻质网格分隔线）。
 * - 当 [visualBitmap] 为空时，绘制 4×4 亚克力像素色块（扩展数据使用专属配色 4×4 网格，避免空白或杂色）。
 * - 当 [isVideo] 为 `true` 时，在预览框右下角叠加高对比度圆形深色底板与白色播放三角角标。
 * - 当 [extendedDataType] 非空且无缩略图时，在右下角叠加该扩展类型的专属圆点徽标。
 *
 * @param drawScope Canvas 绘制作用域。
 * @param centerX 预览框中心 X。
 * @param centerY 预览框中心 Y。
 * @param cellColors 16 格像素颜色数组。
 * @param cellAlpha 16 格像素可见度数组。
 * @param elapsedSec 舞台累计秒数。
 * @param isLaserActive 是否显示青色激光扫描光束。
 * @param cardBg 图标卡片底座背景色（适配四态主题）。
 * @param cardBorder 图标卡片边框色（适配四态主题）。
 * @param visualBitmap 可选的隐私模糊缩略图位图。
 * @param isVideo 是否为视频类媒体项（显示播放三角角标）。
 * @param extendedDataType 当前项扩展数据类型（普通应用为 `null`）。
 * @param previewClipPath 复用的缩略图圆角裁剪路径（避免逐帧分配）。
 * @param playBadgePath 复用的视频播放三角路径（避免逐帧分配）。
 */
private fun drawLiveIconPixelGrid(
    drawScope: DrawScope,
    centerX: Float,
    centerY: Float,
    cellColors: Array<Color>,
    cellAlpha: FloatArray,
    elapsedSec: Float,
    isLaserActive: Boolean,
    cardBg: Color,
    cardBorder: Color,
    visualBitmap: ImageBitmap? = null,
    isVideo: Boolean = false,
    extendedDataType: ExtendedDataType? = null,
    previewClipPath: Path = Path(),
    playBadgePath: Path = Path()
) {
    val w = drawScope.size.width
    val h = drawScope.size.height
    val gridSize = (minOf(w, h) * 0.18f).coerceIn(48f, 80f)
    val left = centerX - gridSize * 0.5f
    val top = centerY - gridSize * 0.5f
    val pad = 4f
    val cellSize = (gridSize - pad * 5f) / 4f

    // 图标外框圆角纸卡底座。
    drawScope.drawRoundRect(
        color = cardBg.copy(alpha = 0.94f),
        topLeft = Offset(left - 4f, top - 4f),
        size = Size(gridSize + 8f, gridSize + 8f),
        cornerRadius = CornerRadius(12f, 12f)
    )

    if (visualBitmap != null) {
        // 1. 存在隐私模糊缩略图：在圆角区域内绘制真实模糊缩略图，并叠加 4×4 网格切片遮罩。
        val innerLeft = left + pad
        val innerTop = top + pad
        val innerSize = (gridSize - pad * 2f).coerceAtLeast(4f)
        val sliceStep = innerSize / 4f

        previewClipPath.reset()
        previewClipPath.addRoundRect(
            RoundRect(
                rect = Rect(innerLeft, innerTop, innerLeft + innerSize, innerTop + innerSize),
                cornerRadius = CornerRadius(8f, 8f)
            )
        )
        drawScope.clipPath(previewClipPath) {
            drawImage(
                image = visualBitmap,
                dstOffset = IntOffset(innerLeft.roundToInt(), innerTop.roundToInt()),
                dstSize = IntSize(
                    innerSize.roundToInt().coerceAtLeast(1),
                    innerSize.roundToInt().coerceAtLeast(1)
                )
            )

            // 逐格叠加 4×4 切片遮罩：已切走的格子淡出/变暗，未切走格子保留模糊图与轻网格线。
            for (row in 0 until 4) {
                for (col in 0 until 4) {
                    val idx = row * 4 + col
                    val cx = innerLeft + col * sliceStep
                    val cy = innerTop + row * sliceStep
                    val alpha = cellAlpha[idx].coerceIn(0.08f, 1f)
                    val dimAlpha = (1f - alpha).coerceIn(0f, 0.82f)
                    if (dimAlpha > 0.04f) {
                        drawRect(
                            color = cardBg.copy(alpha = dimAlpha),
                            topLeft = Offset(cx, cy),
                            size = Size(sliceStep, sliceStep)
                        )
                    }
                    drawRect(
                        color = Color.White.copy(alpha = 0.28f * alpha),
                        topLeft = Offset(cx, cy),
                        size = Size(sliceStep, sliceStep),
                        style = Stroke(width = 1.1f)
                    )
                }
            }
        }
    } else {
        // 2. 无缩略图：绘制 4×4 真实应用图标或扩展数据专属配色像素方块。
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
    }

    // 清晰外框。
    drawScope.drawRoundRect(
        color = cardBorder,
        topLeft = Offset(left - 4f, top - 4f),
        size = Size(gridSize + 8f, gridSize + 8f),
        cornerRadius = CornerRadius(12f, 12f),
        style = Stroke(width = 2.2f)
    )

    // 视频类型在预览框右下角叠加精致播放三角角标；非视频扩展数据（无图时）叠加专属色徽标点。
    if (isVideo) {
        val badgeRadius = (gridSize * 0.19f).coerceIn(9f, 14f)
        val badgeCenterX = left + gridSize - badgeRadius * 0.72f
        val badgeCenterY = top + gridSize - badgeRadius * 0.72f
        drawScope.drawCircle(
            color = Color(0xD91A1C22),
            radius = badgeRadius,
            center = Offset(badgeCenterX, badgeCenterY)
        )
        drawScope.drawCircle(
            color = Color.White.copy(alpha = 0.92f),
            radius = badgeRadius,
            center = Offset(badgeCenterX, badgeCenterY),
            style = Stroke(width = 1.6f)
        )
        val triR = badgeRadius * 0.48f
        playBadgePath.reset()
        playBadgePath.moveTo(badgeCenterX - triR * 0.55f, badgeCenterY - triR * 0.85f)
        playBadgePath.lineTo(badgeCenterX + triR * 0.95f, badgeCenterY)
        playBadgePath.lineTo(badgeCenterX - triR * 0.55f, badgeCenterY + triR * 0.85f)
        playBadgePath.close()
        drawScope.drawPath(path = playBadgePath, color = Color.White)
    } else if (extendedDataType != null && visualBitmap == null) {
        val spec = ExtendedAnimationVisualProvider.visualSpec(extendedDataType)
        val dotRadius = (gridSize * 0.13f).coerceIn(6f, 9.5f)
        val dotCenter = Offset(
            x = left + gridSize - dotRadius * 0.75f,
            y = top + gridSize - dotRadius * 0.75f
        )
        drawScope.drawCircle(
            color = Color(spec.primaryColor),
            radius = dotRadius,
            center = dotCenter
        )
        drawScope.drawCircle(
            color = cardBorder,
            radius = dotRadius,
            center = dotCenter,
            style = Stroke(width = 1.6f)
        )
    }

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
 *
 * 坐标衔接约定：
 * - 所有纸箱统一在舞台右侧活动，彻底让出左侧给 4×4×4 亚克力立方体底座。
 * - `RESTORE_ARRIVE_UNSEAL` 与 `VERIFY_ARRIVE` 仅在首件任务（[isFirstMainItem] 为 `true`）时从右侧候场位
 *   ([waitingX], [waitingY]) 平滑向左滑入主工位；后续任务因前一件交接阶段已由候场纸箱平滑补位至主工位，
 *   直接停驻于 ([baseBoxX], [baseBoxY]) 衔接，避免交接瞬间跳变。
 * - `BACKUP_DISPATCH`、`RESTORE_HANDOFF` 与 `VERIFY_STAMP_DISPATCH` 的离场终点与 `outgoingBox`
 *   在 `progress = 0f` 时的起点严格一致，确保离场连续无闪跳。
 *
 * @param direction 编排方向（正向打包、反向恢复或完整性校验）。
 * @param phase 当前主线视觉编排阶段。
 * @param phaseT 当前阶段归一化进度（`0f..1f`）。
 * @param baseBoxX 主工位基准 X。
 * @param baseBoxY 主工位基准 Y。
 * @param waitingX 右侧候场排队位 X。
 * @param waitingY 右侧候场排队位 Y。
 * @param waitingBoxUnit 右侧候场纸箱基准单位尺寸。
 * @param stageWidth 舞台画布宽度。
 * @param boxUnit 主工位纸箱基准单位尺寸。
 * @param scaleX 果冻冲击水平缩放系数。
 * @param scaleY 果冻冲击垂直缩放系数。
 * @param elapsedSec 舞台累计活跃秒数（用于周期性眨眼）。
 * @param isCorrupted 当前项是否为质检损坏归档。
 * @param xrayScanProgress 质检 X 光扫描进度（`0f..1f`）。
 * @param isFirstMainItem 当前是否为本批次首件主线任务。
 * @return 主工位纸箱的 2.5D 渲染姿态快照。
 */
private fun computeMainBoxPose(
    direction: ChoreographyDirection,
    phase: ChoreographyPhase,
    phaseT: Float,
    baseBoxX: Float,
    baseBoxY: Float,
    waitingX: Float,
    waitingY: Float,
    waitingBoxUnit: Float,
    stageWidth: Float,
    boxUnit: Float,
    scaleX: Float,
    scaleY: Float,
    elapsedSec: Float,
    isCorrupted: Boolean,
    xrayScanProgress: Float,
    isFirstMainItem: Boolean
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
            // 已封纸箱向右上方平滑离场，为下方自右侧候场位向左滑入的新空箱让出清晰通道。
            val ease = IsometricMath.easeInOutCubic(phaseT.coerceIn(0f, 1f))
            CardboardBoxPose(
                originX = baseBoxX + ease * stageWidth * 0.28f,
                originY = baseBoxY - ease * boxUnit * 1.15f,
                boxUnit = boxUnit * (1f - ease * 0.08f),
                backFlapsClose = 1f,
                frontFlapsClose = 1f,
                tapeProgress = 1f,
                stampProgress = 1f,
                mood = BoxMood.DISPATCH_ZOOM,
                dispatchSpeedFactor = (1f - ease * 0.35f).coerceIn(0f, 1f)
            )
        }

        ChoreographyPhase.RESTORE_ARRIVE_UNSEAL -> {
            // 首件从右侧候场位平滑向左滑入主工位；后续件已由上一轮交接补位至主工位，直接原地撕胶开盖无跳变。
            val arriveEase = if (isFirstMainItem) {
                IsometricMath.easeInOutCubic((phaseT / 0.40f).coerceIn(0f, 1f))
            } else {
                1f
            }
            val unsealT = ((phaseT - 0.40f) / 0.60f).coerceIn(0f, 1f)
            val tapeRemain = (1f - unsealT * 2.1f).coerceIn(0f, 1f)
            val flapsClose = (1f - ((unsealT - 0.25f) / 0.75f).coerceIn(0f, 1f))
            CardboardBoxPose(
                originX = waitingX + (baseBoxX - waitingX) * arriveEase,
                originY = waitingY + (baseBoxY - waitingY) * arriveEase,
                boxUnit = waitingBoxUnit + (boxUnit - waitingBoxUnit) * arriveEase,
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
            // 空箱向右上方平滑回收离场，同时右侧候场封箱自下方平滑向左补入主工位。
            val ease = IsometricMath.easeInOutCubic(phaseT.coerceIn(0f, 1f))
            CardboardBoxPose(
                originX = baseBoxX + ease * stageWidth * 0.28f,
                originY = baseBoxY - ease * boxUnit * 1.15f,
                boxUnit = boxUnit * (1f - ease * 0.08f),
                mood = BoxMood.DISPATCH_ZOOM,
                dispatchSpeedFactor = (1f - ease * 0.45f).coerceIn(0f, 1f)
            )
        }

        ChoreographyPhase.VERIFY_ARRIVE -> {
            // 首件从右侧候场位向左滑入 X 光门架；后续件已于上一轮出库阶段补位至主工位。
            val ease = if (isFirstMainItem) {
                IsometricMath.easeInOutCubic(phaseT.coerceIn(0f, 1f))
            } else {
                1f
            }
            CardboardBoxPose(
                originX = waitingX + (baseBoxX - waitingX) * ease,
                originY = waitingY + (baseBoxY - waitingY) * ease,
                boxUnit = waitingBoxUnit + (boxUnit - waitingBoxUnit) * ease,
                backFlapsClose = 1f,
                frontFlapsClose = 1f,
                tapeProgress = 1f,
                mood = BoxMood.XRAY_INSPECT
            )
        }

        ChoreographyPhase.VERIFY_XRAY_SCAN -> {
            // 穿过 X 光扫描门架时纸箱变为半透明透视壳体，完整呈现内部 4×4×4 体素块。
            val xrayIntensity = sin(xrayScanProgress.coerceIn(0.15f, 0.85f) * PI.toFloat())
                .coerceIn(0.65f, 1f)
            CardboardBoxPose(
                originX = baseBoxX,
                originY = baseBoxY,
                boxUnit = boxUnit,
                backFlapsClose = 1f,
                frontFlapsClose = 1f,
                tapeProgress = 1f,
                mood = BoxMood.XRAY_INSPECT,
                xrayAlpha = xrayIntensity
            )
        }

        ChoreographyPhase.VERIFY_STAMP_DISPATCH -> {
            // 前 42% 猛力盖章（绿章/红章），后 58% 正常件向右上方出库、损坏件向右下方分流离场。
            val stampProg = (phaseT / 0.42f).coerceIn(0f, 1f)
            val dispatchT = ((phaseT - 0.42f) / 0.58f).coerceIn(0f, 1f)
            val ease = IsometricMath.easeInOutCubic(dispatchT)
            val targetOffsetY = if (isCorrupted) ease * boxUnit * 0.55f else -ease * boxUnit * 1.15f
            CardboardBoxPose(
                originX = baseBoxX + ease * stageWidth * 0.28f,
                originY = baseBoxY + targetOffsetY,
                boxUnit = boxUnit * (1f - ease * 0.08f),
                scaleX = scaleX,
                scaleY = scaleY,
                backFlapsClose = 1f,
                frontFlapsClose = 1f,
                tapeProgress = 1f,
                stampProgress = stampProg,
                stampIsCorrupted = isCorrupted,
                mood = if (isCorrupted) BoxMood.CORRUPTED_ALERT else BoxMood.SEALED_WINK,
                dispatchSpeedFactor = dispatchT
            )
        }

        ChoreographyPhase.ALL_DONE -> CardboardBoxPose(
            originX = baseBoxX,
            originY = baseBoxY,
            boxUnit = boxUnit,
            backFlapsClose = if (direction == ChoreographyDirection.RESTORE) 0f else 1f,
            frontFlapsClose = if (direction == ChoreographyDirection.RESTORE) 0f else 1f,
            tapeProgress = if (direction == ChoreographyDirection.RESTORE) 0f else 1f,
            stampProgress = if (direction == ChoreographyDirection.RESTORE) 0f else 1f,
            stampIsCorrupted = direction == ChoreographyDirection.VERIFY && isCorrupted,
            mood = if (direction == ChoreographyDirection.VERIFY && isCorrupted) {
                BoxMood.CORRUPTED_ALERT
            } else {
                BoxMood.SEALED_WINK
            }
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
 * 绘制活跃流水线期间漂浮的暖光/青光星尘粒子。
 *
 * @param drawScope Canvas 绘制作用域。
 * @param elapsedSec 舞台累计活跃秒数。
 * @param sparkleColor 星尘基准色。
 */
private fun drawFloatingSparkles(
    drawScope: DrawScope,
    elapsedSec: Float,
    sparkleColor: Color
) {
    val w = drawScope.size.width
    val h = drawScope.size.height
    for (i in 0 until 5) {
        val fx = w * (0.14f + i * 0.19f)
        val fy = h * (0.24f + ((i * 37) % 30) / 100f) + sin(elapsedSec * 1.4f + i) * 5f
        drawScope.drawCircle(
            color = sparkleColor.copy(alpha = 0.22f),
            radius = 3.5f + (i % 2) * 1.5f,
            center = Offset(fx, fy)
        )
    }
}
