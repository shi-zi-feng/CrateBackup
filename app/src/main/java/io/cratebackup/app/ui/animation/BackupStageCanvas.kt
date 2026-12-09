package io.cratebackup.app.ui.animation

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.ActiveBackupState
import io.cratebackup.app.domain.BackupStage
import io.cratebackup.app.ui.theme.CrateColors
import kotlin.math.PI
import kotlin.math.sin

/**
 * 主备份工坊 2.5D 舞台实时物理状态机。
 *
 * 在单次 `withFrameNanos` 循环内统一推进：
 * - 抛物线亚克力切片粒子系统（[sliceSystem]）
 * - 左下角 4×4×4 等轴测亚克力像素立方体（[cubeState]）
 * - 入箱抛物线飞行进度（[packFlightT]）与纸箱果冻挤压弹跳（[boxImpactT]）
 * - 四折耳分步闭合（[sealT]）、封箱胶带与 BLAKE3 印章
 * - 传送带发运滑出与新纸箱滑入（[dispatchT]）
 */
private class BackupStagePhysicsState {
    /** 抛物线切片粒子池。 */
    val sliceSystem = ParabolicSliceSystem(capacity = 36)

    /** 4×4×4 亚克力像素立方体状态。 */
    val cubeState = AcrylicVoxelCubeState()

    /** 已为当前应用发射过的最大切片索引（`-1` 表示尚未开始）。 */
    var lastEmittedChunk: Int = -1

    /** 当前绑定的应用唯一键（`userId:packageName`），切换应用或分身实例时自动重置立方体。 */
    var boundAppKey: String? = null

    /** 上一帧所属的备份阶段。 */
    var lastStage: BackupStage = BackupStage.IDLE

    /** 舞台全局累计运行时间（秒），用于待机呼吸、眨眼与光束扫描。 */
    var elapsedSec: Float = 0f

    /** 传送带累计滚动像素位移。 */
    var beltScrollPx: Float = 0f

    /** `PACKING_BOX` 阶段：完整立方体沿抛物线飞入纸箱的归一化进度（`0f..1f`）。 */
    var packFlightT: Float = 0f

    /** `PACKING_BOX` 立方体落入箱底后触发的果冻挤压弹跳计时（`0f..1f`）。 */
    var boxImpactT: Float = 0f

    /** `SEALING` 阶段总进度（`0f..1f`）：折耳闭合 -> 胶带拉合 -> BLAKE3 印章。 */
    var sealT: Float = 0f

    /** `DISPATCHING` 阶段总进度（`0f..1f`）：封箱右移发运 + 新空箱左侧滑入。 */
    var dispatchT: Float = 0f

    /**
     * 推进一帧物理与编排状态。
     *
     * @param dtSec 帧间隔时间（秒）。
     * @param backup 最新备份领域状态。
     */
    fun step(dtSec: Float, backup: ActiveBackupState) {
        elapsedSec += dtSec
        val currentAppKey = backup.currentApp?.appKey
        val palette = resolvePalette(backup.currentApp?.accentColors)

        // 切换到新应用（含同一包名的不同分身空间）时重置切片与立方体。
        if (currentAppKey != null && currentAppKey != boundAppKey) {
            boundAppKey = currentAppKey
            lastEmittedChunk = -1
            sliceSystem.reset()
            cubeState.reset()
            packFlightT = 0f
            boxImpactT = 0f
            sealT = 0f
            dispatchT = 0f
        }

        // 检测阶段跳变，触发阶段入口初始化。
        if (backup.stage != lastStage) {
            onStageTransition(backup.stage, palette)
            lastStage = backup.stage
        }

        when (backup.stage) {
            BackupStage.IDLE,
            BackupStage.COMPLETED,
            BackupStage.FAILED,
            BackupStage.CANCELLED -> {
                beltScrollPx += dtSec * 18f
            }

            BackupStage.SCANNING -> {
                beltScrollPx += dtSec * 24f
            }

            BackupStage.SLICING -> {
                beltScrollPx += dtSec * 30f
                val targetChunk = backup.chunkIndex.coerceIn(0, AcrylicVoxelCubeState.TOTAL_VOXELS)
                // 逐块发射新增切片，避免瞬间跳帧时漏发。
                val maxPerFrame = 4
                var emitted = 0
                while (lastEmittedChunk + 1 < targetChunk && emitted < maxPerFrame) {
                    lastEmittedChunk++
                    val color = palette[lastEmittedChunk % palette.size]
                    sliceSystem.emitSlice(voxelIndex = lastEmittedChunk, color = color)
                    emitted++
                }
            }

            BackupStage.PACKING_BOX -> {
                beltScrollPx += dtSec * 26f
                // 确保 64 颗体素均已就位后再起飞。
                if (cubeState.landedCount < AcrylicVoxelCubeState.TOTAL_VOXELS) {
                    cubeState.fillAllImmediately(palette)
                }
                if (packFlightT < 1f) {
                    packFlightT = (packFlightT + dtSec * 1.65f).coerceAtMost(1f)
                } else if (boxImpactT < 1f) {
                    boxImpactT = (boxImpactT + dtSec * 2.2f).coerceAtMost(1f)
                }
            }

            BackupStage.SEALING -> {
                beltScrollPx += dtSec * 20f
                if (boxImpactT < 1f) {
                    boxImpactT = (boxImpactT + dtSec * 2.5f).coerceAtMost(1f)
                }
                sealT = (sealT + dtSec * 1.25f).coerceAtMost(1f)
            }

            BackupStage.DISPATCHING -> {
                beltScrollPx += dtSec * 240f
                dispatchT = (dispatchT + dtSec * 1.45f).coerceAtMost(1f)
            }
        }

        // 推进所有飞行切片与体素弹跳。
        sliceSystem.step(dtSec) { voxelIdx, color ->
            cubeState.landVoxel(voxelIdx, color)
        }
        cubeState.step(dtSec)
    }

    /**
     * 处理阶段切换时的局部动画复位。
     */
    private fun onStageTransition(newStage: BackupStage, palette: List<Color>) {
        when (newStage) {
            BackupStage.IDLE -> {
                boundAppKey = null
                lastEmittedChunk = -1
                sliceSystem.reset()
                cubeState.reset()
                packFlightT = 0f
                boxImpactT = 0f
                sealT = 0f
                dispatchT = 0f
            }

            BackupStage.SCANNING -> {
                lastEmittedChunk = -1
                sliceSystem.reset()
                cubeState.reset()
                packFlightT = 0f
                boxImpactT = 0f
                sealT = 0f
                dispatchT = 0f
            }

            BackupStage.PACKING_BOX -> {
                sliceSystem.reset()
                cubeState.fillAllImmediately(palette)
                packFlightT = 0f
                boxImpactT = 0f
            }

            BackupStage.SEALING -> {
                packFlightT = 1f
                sealT = 0f
            }

            BackupStage.DISPATCHING -> {
                sealT = 1f
                dispatchT = 0f
            }

            BackupStage.COMPLETED,
            BackupStage.FAILED,
            BackupStage.CANCELLED -> {
                sliceSystem.reset()
            }

            BackupStage.SLICING -> Unit
        }
    }

    /**
     * 将应用图标提取的 ARGB 色板转为 Compose [Color] 列表，缺省时回退到工坊亚克力配色。
     */
    private fun resolvePalette(accentColors: List<Int>?): List<Color> {
        if (accentColors.isNullOrEmpty()) return AcrylicVoxelCubeState.DEFAULT_PALETTE
        return accentColors.map { Color(it) }
    }
}

/**
 * 打包工坊中央 2.5D 等轴测核心动画舞台。
 *
 * 完整编排：
 * 1. 顶部扫描光束发射口 -> 抛物线亚克力数据切片粒子流。
 * 2. 左下角 45° 等轴测 4×4×4 半透明亚克力像素立方体逐块拼接成型。
 * 3. `PACKING_BOX`：成型亚克力立方体沿高抛物线跃入右侧敞开的卡通瓦楞纸箱 -> 纸箱果冻挤压回弹。
 * 4. `SEALING`：四片纸箱折耳依次合拢 -> 琥珀色封箱胶带拉合 + 星光爆发 -> BLAKE3 绿色印章盖章。
 * 5. `DISPATCHING`：传送带加速，封好箱的纸箱带速度线与尘烟向右发运，新空箱从左侧滑入。
 *
 * @param activeBackup 当前实时备份进度状态。
 * @param modifier 外部布局修饰符。
 */
@Composable
fun BackupStageCanvas(
    activeBackup: ActiveBackupState,
    modifier: Modifier = Modifier
) {
    val latestBackup by rememberUpdatedState(activeBackup)
    val physics = remember { BackupStagePhysicsState() }
    val scratch = remember { IsoDrawScratch() }
    var frameTick by remember { mutableIntStateOf(0) }

    // 单一硬件同步 60/120fps 物理循环。
    LaunchedEffect(Unit) {
        var lastNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastNanos != 0L) {
                    val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    physics.step(dt, latestBackup)
                    frameTick++
                }
                lastNanos = frameNanos
            }
        }
    }

    val stageShape = RoundedCornerShape(24.dp)
    Box(
        modifier = modifier
            .clip(stageShape)
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        CrateColors.KraftPaperSurface,
                        CrateColors.KraftPaperLight,
                        CrateColors.KraftPaperDeep.copy(alpha = 0.65f)
                    )
                )
            )
            .border(2.dp, CrateColors.InkOutline, stageShape)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // 读取 frameTick 以在每帧触发零分配 Canvas 重绘。
            val tickUnused = frameTick
            if (tickUnused < 0) return@Canvas

            val w = size.width
            val h = size.height
            val backup = latestBackup

            // 1. 绘制工坊牛皮纸淡网格与温暖氛围背景。
            drawWorkshopBackdrop(this, physics.elapsedSec)

            // 2. 顶部扫描光束发射口光晕（扫描与切片阶段点亮）。
            if (backup.stage == BackupStage.SCANNING || backup.stage == BackupStage.SLICING) {
                drawScanEmitterGlow(this, physics.elapsedSec)
            }

            // 关键几何定位：左下角亚克力立方体 & 右下角传送带纸箱。
            val voxelUnit = (minOf(w, h) * 0.058f).coerceIn(10f, 24f)
            val cubeOriginX = w * 0.25f
            val cubeOriginY = h * 0.72f

            val boxUnit = (minOf(w, h) * 0.145f).coerceIn(22f, 56f)
            val baseBoxX = w * 0.70f
            val baseBoxY = h * 0.66f
            val beltY = baseBoxY + boxUnit * 1.92f

            // 3. 绘制底部卡通传送带。
            CartoonCardboardBoxRenderer.drawConveyorBelt(
                drawScope = this,
                beltLeft = w * 0.44f,
                beltRight = w * 0.96f,
                beltCenterY = beltY,
                beltHeight = boxUnit * 0.44f,
                scrollOffsetPx = physics.beltScrollPx
            )

            // 4. 计算主纸箱姿态（含果冻挤压、四折耳闭合、胶带、印章、发运位移）。
            val blink = if (physics.elapsedSec % 3.8f > 3.65f) 1f else 0f
            val impactWave = if (physics.boxImpactT > 0f && physics.boxImpactT < 1f) {
                IsometricMath.dampedBounceWave(physics.boxImpactT)
            } else {
                0f
            }
            val scaleX = 1f + impactWave * 0.16f
            val scaleY = 1f - impactWave * 0.16f

            val backFlapsClose = when (backup.stage) {
                BackupStage.SEALING -> (physics.sealT / 0.38f).coerceIn(0f, 1f)
                BackupStage.DISPATCHING -> 1f
                else -> 0f
            }
            val frontFlapsClose = when (backup.stage) {
                BackupStage.SEALING -> ((physics.sealT - 0.20f) / 0.38f).coerceIn(0f, 1f)
                BackupStage.DISPATCHING -> 1f
                else -> 0f
            }
            val tapeProgress = when (backup.stage) {
                BackupStage.SEALING -> ((physics.sealT - 0.50f) / 0.30f).coerceIn(0f, 1f)
                BackupStage.DISPATCHING -> 1f
                else -> 0f
            }
            val tapeSparkle = if (backup.stage == BackupStage.SEALING && physics.sealT in 0.72f..0.96f) {
                sin(((physics.sealT - 0.72f) / 0.24f) * PI.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            val stampProgress = when (backup.stage) {
                BackupStage.SEALING -> ((physics.sealT - 0.74f) / 0.26f).coerceIn(0f, 1f)
                BackupStage.DISPATCHING -> 1f
                else -> 0f
            }

            val dispatchEase = IsometricMath.easeInOutCubic(physics.dispatchT)
            val boxOffsetX = if (backup.stage == BackupStage.DISPATCHING) {
                dispatchEase * w * 0.62f
            } else {
                0f
            }

            val boxMood = when (backup.stage) {
                BackupStage.IDLE, BackupStage.COMPLETED -> BoxMood.IDLE
                BackupStage.SCANNING, BackupStage.SLICING -> BoxMood.EXCITED_WATCHING
                BackupStage.PACKING_BOX -> BoxMood.CATCH_SQUASH
                BackupStage.SEALING -> BoxMood.SEALED_WINK
                BackupStage.DISPATCHING -> BoxMood.DISPATCH_ZOOM
                BackupStage.FAILED, BackupStage.CANCELLED -> BoxMood.IDLE
            }

            val mainBoxPose = CardboardBoxPose(
                originX = baseBoxX + boxOffsetX,
                originY = baseBoxY,
                boxUnit = boxUnit,
                scaleX = scaleX,
                scaleY = scaleY,
                backFlapsClose = backFlapsClose,
                frontFlapsClose = frontFlapsClose,
                tapeProgress = tapeProgress,
                tapeSparkle = tapeSparkle,
                stampProgress = stampProgress,
                mood = boxMood,
                blinkAmount = blink,
                dispatchSpeedFactor = if (backup.stage == BackupStage.DISPATCHING) {
                    (1f - dispatchEase * 0.4f).coerceIn(0f, 1f)
                } else {
                    0f
                }
            )

            // 5. 若处于发运阶段后半程，绘制从左侧滑入的下一个全新敞口纸箱。
            if (backup.stage == BackupStage.DISPATCHING && physics.dispatchT > 0.35f) {
                val enterT = IsometricMath.easeOutBack(((physics.dispatchT - 0.35f) / 0.65f).coerceIn(0f, 1f), 1.1f)
                val incomingPose = CardboardBoxPose(
                    originX = baseBoxX - (1f - enterT) * w * 0.42f,
                    originY = baseBoxY,
                    boxUnit = boxUnit,
                    mood = BoxMood.IDLE,
                    blinkAmount = 0f
                )
                CartoonCardboardBoxRenderer.drawBoxBackLayer(this, incomingPose, scratch)
                CartoonCardboardBoxRenderer.drawBoxFrontLayer(this, incomingPose, scratch)
            }

            // 6. 绘制主纸箱后层（内腔 + 后折耳），为立方体落入箱内腾出真实层次。
            CartoonCardboardBoxRenderer.drawBoxBackLayer(this, mainBoxPose, scratch)

            // 7. 绘制 4×4×4 亚克力像素立方体：
            //    - 扫描/切片阶段：安放在左下角底座逐块生长。
            //    - 入箱阶段：沿高抛物线跃入纸箱开口内并缩入箱腔。
            when (backup.stage) {
                BackupStage.PACKING_BOX -> {
                    val t = IsometricMath.easeInOutCubic(physics.packFlightT)
                    val startPt = Offset(cubeOriginX, cubeOriginY)
                    val endPt = Offset(baseBoxX, baseBoxY - boxUnit * 0.12f)
                    val ctrlPt = Offset((startPt.x + endPt.x) * 0.5f, minOf(startPt.y, endPt.y) - h * 0.48f)
                    val flyPos = IsometricMath.evalQuadraticBezier(startPt, ctrlPt, endPt, t)
                    val flyScale = 1f - 0.22f * t
                    val alpha = if (physics.packFlightT >= 0.96f) 0f else 1f
                    AcrylicVoxelCubeRenderer.drawCube(
                        drawScope = this,
                        state = physics.cubeState,
                        originX = flyPos.x,
                        originY = flyPos.y,
                        voxelUnit = voxelUnit * flyScale,
                        scratch = scratch,
                        drawFloorShadow = false,
                        alphaScale = alpha
                    )
                }

                BackupStage.SEALING, BackupStage.DISPATCHING -> {
                    // 立方体已落入纸箱内部，不再显示于左下角底座；仅保留空底座轮廓。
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

                else -> {
                    // 待机时展示呼吸悬浮的 2×2 迷你示范提示，运行中展示真实 64 块累积进度。
                    AcrylicVoxelCubeRenderer.drawCube(
                        drawScope = this,
                        state = physics.cubeState,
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

            // 9. 绘制最前景沿抛物线飞行的亚克力切片粒子流。
            physics.sliceSystem.draw(
                drawScope = this,
                cubeOriginX = cubeOriginX,
                cubeOriginY = cubeOriginY,
                voxelUnit = voxelUnit,
                scratch = scratch
            )
        }

        // 左上角舞台状态徽章。
        StageStatusPill(
            stage = activeBackup.stage,
            statusMessage = activeBackup.statusMessage,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(12.dp)
        )
    }
}

/**
 * 绘制工坊舞台的淡牛皮纸方格参考线与漂浮暖光星尘。
 */
private fun drawWorkshopBackdrop(drawScope: DrawScope, elapsedSec: Float) {
    val w = drawScope.size.width
    val h = drawScope.size.height
    val gridStep = 32f
    val gridColor = CrateColors.CardboardDark.copy(alpha = 0.08f)

    var x = gridStep
    while (x < w) {
        drawScope.drawLine(
            color = gridColor,
            start = Offset(x, 0f),
            end = Offset(x, h),
            strokeWidth = 1f
        )
        x += gridStep
    }
    var y = gridStep
    while (y < h) {
        drawScope.drawLine(
            color = gridColor,
            start = Offset(0f, y),
            end = Offset(w, y),
            strokeWidth = 1f
        )
        y += gridStep
    }

    // 柔和漂浮工坊星尘点。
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

/**
 * 绘制顶部居中扫描出口的青色激光光晕与脉冲射线。
 */
private fun drawScanEmitterGlow(drawScope: DrawScope, elapsedSec: Float) {
    val cx = drawScope.size.width * 0.5f
    val pulse = 0.72f + 0.28f * sin(elapsedSec * 9f)
    drawScope.drawCircle(
        color = CrateColors.LaserCyan.copy(alpha = 0.22f * pulse),
        radius = 44f * pulse,
        center = Offset(cx, 6f)
    )
    drawScope.drawLine(
        color = CrateColors.LaserCyan.copy(alpha = 0.75f * pulse),
        start = Offset(cx - 42f, 4f),
        end = Offset(cx + 42f, 4f),
        strokeWidth = 4f,
        cap = StrokeCap.Round
    )
}

/**
 * 舞台左上角当前工坊阶段实时提示胶囊。
 *
 * @param stage 当前备份流水线阶段。
 * @param statusMessage 后端提供的详细状态描述。
 * @param modifier 外部修饰符。
 */
@Composable
private fun StageStatusPill(
    stage: BackupStage,
    statusMessage: String,
    modifier: Modifier = Modifier
) {
    val (dotColor, label) = when (stage) {
        BackupStage.IDLE -> CrateColors.CardboardDark to "工坊待命 · 选择应用开始打包"
        BackupStage.SCANNING -> CrateColors.LaserCyan to "激光扫描应用数据..."
        BackupStage.SLICING -> CrateColors.AcrylicCyan to "切片拼装亚克力方块"
        BackupStage.PACKING_BOX -> CrateColors.TapeAmber to "亚克力方块入箱！"
        BackupStage.SEALING -> CrateColors.StampGreen to "封箱贴胶 · BLAKE3 盖章"
        BackupStage.DISPATCHING -> CrateColors.AcrylicCoral to "传送带发运归档..."
        BackupStage.COMPLETED -> CrateColors.StampGreen to "打包任务全部完成！"
        BackupStage.FAILED -> CrateColors.DangerRed to "打包遇到错误"
        BackupStage.CANCELLED -> CrateColors.InkMuted to "已取消本次打包"
    }
    val displayText = if (statusMessage.isNotBlank() && stage != BackupStage.IDLE) {
        statusMessage
    } else {
        label
    }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(CrateColors.CreamCard.copy(alpha = 0.92f))
            .border(1.5.dp, CrateColors.InkOutline, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = displayText,
            style = MaterialTheme.typography.labelMedium.copy(
                color = CrateColors.InkOutline,
                fontWeight = FontWeight.Bold
            ),
            maxLines = 1
        )
    }
}
