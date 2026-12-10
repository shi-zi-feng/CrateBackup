package io.cratebackup.app.ui.animation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import io.cratebackup.app.ui.theme.CrateColors
import kotlin.math.exp

/**
 * 工坊 2.5D 舞台编排方向。
 */
enum class ChoreographyDirection {
    /** 正向打包模式：真实图标 4×4 切片 -> 实心亚克力立方体 -> 跃入纸箱 -> 封箱盖章 -> 发运。 */
    BACKUP,

    /** 反向恢复模式：封箱入场 -> 撕胶开盖 -> 亚克力立方体跃出 -> 切片向上飞回重建 4×4 图标。 */
    RESTORE
}

/**
 * 编排队列中的单个应用/归档视觉任务项。
 *
 * @property key 唯一键（打包时为 `app.appKey`，恢复时为 `archive.id`）。
 * @property label 展示名称。
 * @property iconPixelGrid 真实应用图标提取的 4×4（16 色）ARGB 像素网格。
 * @property accentColors 备用应用高亮色板。
 */
data class ChoreographyItem(
    val key: String,
    val label: String,
    val iconPixelGrid: List<Int>,
    val accentColors: List<Int>
)

/**
 * 解耦连续编排机的细粒度视觉阶段。
 */
enum class ChoreographyPhase {
    /** 队列尚未开始。 */
    IDLE,

    /** 打包：激光扫描顶部 4×4 真实图标并逐块抛入左下角实心亚克力立方体。 */
    BACKUP_SLICE,

    /** 打包：完整 4×4×4 实心亚克力立方体抛物线跃入纸箱并触发果冻挤压。 */
    BACKUP_PACK_LEAP,

    /** 打包：四折耳合拢 -> 琥珀胶带拉合星光 -> BLAKE3 盖章。 */
    BACKUP_SEAL,

    /** 打包：传送带发运旧箱向右，同时新空箱自左侧无缝滑入。 */
    BACKUP_DISPATCH,

    /** 恢复：封好箱的纸箱滑入 -> 撕开琥珀胶带并弹开四片折耳。 */
    RESTORE_ARRIVE_UNSEAL,

    /** 恢复：4×4×4 实心亚克力立方体从箱内弹跃而出落到左下角底座。 */
    RESTORE_UNBOX_LEAP,

    /** 恢复：体素从立方体逐块剥离并沿抛物线向上飞入 4×4 图标框重建应用图标。 */
    RESTORE_RECONSTRUCT,

    /** 恢复：空箱滑出，下一只待恢复封箱从左侧无缝接续入场。 */
    RESTORE_HANDOFF,

    /** 队列全部视觉编排已完成并静止。 */
    ALL_DONE
}

/**
 * 生产-消费解耦连续编排状态机。
 *
 * 后端 Rust 引擎与批处理 `su` 以 100% 极限原生速度执行，无需任何 UI 休眠阻塞；
 * 本状态机在 `withFrameNanos` 中以指数平滑动态倍速（`1.0x..2.4x`）流畅消费队列中的每个应用：
 * - `backlog <= 1` 时保持优雅的 `1.0x`（约 1.85s/应用）。
 * - `backlog >= 4` 时平滑加速至 `2.4x`（约 0.77s/应用），绝不瞬移、不生硬跳帧。
 * - 支持一键「跳过动画」直达完成态，并在全部收敛后通过 [isSettled] 暂停 `withFrameNanos`。
 *
 * @property direction 编排方向（正向打包或反向恢复）。
 */
class ChoreographyQueueState(
    val direction: ChoreographyDirection
) {
    /** 双向抛物线亚克力切片粒子系统。 */
    val sliceSystem = ParabolicSliceSystem(capacity = 36)

    /** 4×4×4 实心卡通亚克力立方体状态。 */
    val cubeState = AcrylicVoxelCubeState()

    /** 顶部 4×4 真实图标网格 16 个格子的可见比例（`0f..1f`）：打包时递减剥离，恢复时递增拼回。 */
    val iconCellAlpha: FloatArray = FloatArray(16) { 1f }

    /** 顶部 4×4 真实图标网格当前展示的 16 色像素数组。 */
    val iconCellColors: Array<Color> = Array(16) { AcrylicVoxelCubeState.DEFAULT_PALETTE[it % 5] }

    /** 当前正在视觉演示的队列索引。 */
    var currentIndex: Int = 0
        private set

    /** 已完成全部视觉编排的应用数量。 */
    var visuallyCompletedCount: Int = 0
        private set

    /** 当前视觉编排阶段。 */
    var phase: ChoreographyPhase = ChoreographyPhase.IDLE
        private set

    /** 当前阶段归一化进度（`0f..1f`）。 */
    var phaseT: Float = 0f
        private set

    /** 当前经过指数阻尼平滑后的播放倍速（`1.0f..2.4f`）。 */
    var speedMultiplier: Float = 1f
        private set

    /** 舞台全局累计活跃秒数。 */
    var elapsedSec: Float = 0f
        private set

    /** 传送带累计滚动像素位移。 */
    var beltScrollPx: Float = 0f
        private set

    /** 纸箱接住/弹射立方体后的果冻挤压余震计时（`0f..1f`）。 */
    var boxImpactT: Float = 0f
        private set

    /** 当前应用已发射的正向/反向切片计数（`0..64`）。 */
    private var emittedCount: Int = 0

    /** 当前已绑定的视觉应用键。 */
    private var boundItemKey: String? = null

    /** 是否处于跳过动画完成态。 */
    private var skipped: Boolean = false

    /**
     * 获取当前视觉活跃的应用唯一键（用于顶部应用轮播自动滚动与激光高亮）。
     */
    fun currentVisualKey(items: List<ChoreographyItem>): String? {
        if (phase == ChoreographyPhase.ALL_DONE || phase == ChoreographyPhase.IDLE) return null
        return items.getOrNull(currentIndex)?.key
    }

    /**
     * 判断当前编排机是否已全部静止收敛（用于暂停 `withFrameNanos` 实现零空闲唤醒）。
     */
    fun isSettled(): Boolean {
        if (phase != ChoreographyPhase.IDLE && phase != ChoreographyPhase.ALL_DONE) return false
        if (sliceSystem.hasActiveParticles()) return false
        if (cubeState.hasSettlingPop()) return false
        if (boxImpactT in 0.001f..0.999f) return false
        return true
    }

    /**
     * 立即跳过剩余视觉编排队列，直达平稳完成态。
     *
     * @param totalItems 队列总项数。
     */
    fun skipToComplete(totalItems: Int) {
        skipped = true
        visuallyCompletedCount = totalItems
        currentIndex = totalItems
        phase = ChoreographyPhase.ALL_DONE
        phaseT = 1f
        boxImpactT = 1f
        sliceSystem.reset()
        if (direction == ChoreographyDirection.RESTORE) {
            for (i in 0 until 16) iconCellAlpha[i] = 1f
            cubeState.reset()
        } else {
            for (i in 0 until 16) iconCellAlpha[i] = 0.2f
            cubeState.reset()
        }
    }

    /**
     * 推进一帧连续物理与队列编排。
     *
     * @param dtSec 帧间隔（秒）。
     * @param items 本批次全部待演示应用项。
     * @param completedKeys 后端已完成的应用键集合。
     * @param failedKeys 后端已失败的应用键集合（用于避免失败项导致编排队列卡死在扫描阶段）。
     * @param liveChunkIndex 后端正在处理的实时切片进度（`0..64`，仅打包且当前项未完成时参考）。
     * @param liveActiveKey 后端当前正在处理的活跃应用键。
     * @param isEngineFinished 后端是否已全部执行完毕。
     * @param skipRequested 用户是否触发了「跳过动画」。
     */
    fun step(
        dtSec: Float,
        items: List<ChoreographyItem>,
        completedKeys: Set<String>,
        failedKeys: Set<String> = emptySet(),
        liveChunkIndex: Int,
        liveActiveKey: String?,
        isEngineFinished: Boolean,
        skipRequested: Boolean
    ) {
        if (items.isEmpty()) {
            phase = if (isEngineFinished) ChoreographyPhase.ALL_DONE else ChoreographyPhase.IDLE
            return
        }
        if (skipRequested && !skipped) {
            skipToComplete(items.size)
            return
        }
        if (phase == ChoreographyPhase.ALL_DONE) {
            // 仅让残余弹跳收尾。
            if (boxImpactT in 0.001f..0.999f) {
                boxImpactT = (boxImpactT + dtSec * 3.2f).coerceAtMost(1f)
            }
            cubeState.step(dtSec)
            return
        }

        elapsedSec += dtSec

        // 首次启动队列。
        if (phase == ChoreographyPhase.IDLE) {
            currentIndex = 0
            visuallyCompletedCount = 0
            startItem(items[0])
        }

        // 计算后端积压数量（含已完成与已失败终态项）并指数平滑调整播放倍速（1.0x -> 2.4x）。
        val terminalCount = (completedKeys + failedKeys).size
        val effectiveCompleted = if (isEngineFinished) items.size else terminalCount
        val backlog = (effectiveCompleted - visuallyCompletedCount).coerceAtLeast(0)
        val targetSpeed = when {
            backlog >= 4 -> 2.4f
            backlog == 3 -> 1.95f
            backlog == 2 -> 1.48f
            else -> 1.0f
        }
        val smoothAlpha = 1f - exp(-6.0f * dtSec)
        speedMultiplier += (targetSpeed - speedMultiplier) * smoothAlpha

        val item = items.getOrNull(currentIndex)
        if (item == null) {
            phase = ChoreographyPhase.ALL_DONE
            return
        }
        if (boundItemKey != item.key) {
            startItem(item)
        }

        val itemCompletedByBackend = isEngineFinished || item.key in completedKeys || item.key in failedKeys

        when (phase) {
            ChoreographyPhase.BACKUP_SLICE -> stepBackupSlice(
                dtSec = dtSec,
                itemCompleted = itemCompletedByBackend,
                liveChunk = if (liveActiveKey == item.key) liveChunkIndex else 0
            )

            ChoreographyPhase.BACKUP_PACK_LEAP -> stepBackupPackLeap(dtSec)
            ChoreographyPhase.BACKUP_SEAL -> stepBackupSeal(dtSec)
            ChoreographyPhase.BACKUP_DISPATCH -> stepBackupDispatch(dtSec, items)

            ChoreographyPhase.RESTORE_ARRIVE_UNSEAL -> stepRestoreArriveUnseal(dtSec)
            ChoreographyPhase.RESTORE_UNBOX_LEAP -> stepRestoreUnboxLeap(dtSec)
            ChoreographyPhase.RESTORE_RECONSTRUCT -> stepRestoreReconstruct(
                dtSec = dtSec,
                itemCompleted = itemCompletedByBackend
            )

            ChoreographyPhase.RESTORE_HANDOFF -> stepRestoreHandoff(dtSec, items)

            ChoreographyPhase.IDLE, ChoreographyPhase.ALL_DONE -> Unit
        }

        // 推进双向飞行切片与体素弹跳。
        sliceSystem.step(dtSec) { reverse, voxelIdx, iconCellIdx, color ->
            if (!reverse) {
                cubeState.landVoxel(voxelIdx, color)
            } else {
                iconCellAlpha[iconCellIdx] = (iconCellAlpha[iconCellIdx] + 0.26f).coerceAtMost(1f)
            }
        }
        cubeState.step(dtSec)
    }

    /**
     * 初始化队列中单个应用的视觉状态与真实 4×4 图标颜色矩阵。
     */
    private fun startItem(item: ChoreographyItem) {
        boundItemKey = item.key
        emittedCount = 0
        phaseT = 0f
        boxImpactT = 0f
        sliceSystem.reset()

        val palette = resolveIconGridColors(item.iconPixelGrid, item.accentColors)
        for (i in 0 until 16) {
            iconCellColors[i] = palette[i]
        }

        if (direction == ChoreographyDirection.BACKUP) {
            phase = ChoreographyPhase.BACKUP_SLICE
            cubeState.reset()
            for (i in 0 until 16) iconCellAlpha[i] = 1f
        } else {
            phase = ChoreographyPhase.RESTORE_ARRIVE_UNSEAL
            cubeState.fillFromIconGrid(palette, palette)
            for (i in 0 until 16) iconCellAlpha[i] = 0.10f
        }
    }

    /**
     * 推进正向打包「图标切片 -> 亚克力立方体」阶段。
     */
    private fun stepBackupSlice(dtSec: Float, itemCompleted: Boolean, liveChunk: Int) {
        beltScrollPx += dtSec * 24f * speedMultiplier
        val targetChunks = if (itemCompleted) {
            phaseT = (phaseT + dtSec * speedMultiplier / 0.62f).coerceAtMost(1f)
            (phaseT * 64f).toInt().coerceIn(0, 64)
        } else {
            // 实时跟踪 Rust 切片进度（未完成前最多到 60 块，留出收尾感）。
            liveChunk.coerceIn(4, 60)
        }

        val maxPerFrame = (4 * speedMultiplier).toInt().coerceIn(3, 10)
        var launched = 0
        while (emittedCount < targetChunks && launched < maxPerFrame) {
            val voxelIdx = emittedCount
            val cellIdx = voxelIdx % 16
            val color = iconCellColors[cellIdx]
            val originNorm = iconCellNormPosition(cellIdx)
            sliceSystem.emitForwardSlice(
                voxelIndex = voxelIdx,
                iconCellIndex = cellIdx,
                color = color,
                iconOriginNorm = originNorm,
                speedMultiplier = speedMultiplier
            )
            // 每剥离一层（4 层共 64 块）逐步削减对应图标格亮度，体现真实切割剥离。
            iconCellAlpha[cellIdx] = (iconCellAlpha[cellIdx] - 0.22f).coerceAtLeast(0.14f)
            emittedCount++
            launched++
        }

        if (itemCompleted && emittedCount >= 64 && (phaseT >= 1f || !sliceSystem.hasActiveParticles())) {
            val palette = iconCellColors.toList()
            cubeState.fillFromIconGrid(palette, palette)
            phase = ChoreographyPhase.BACKUP_PACK_LEAP
            phaseT = 0f
            boxImpactT = 0f
        }
    }

    /**
     * 推进正向打包「实心亚克力立方体抛物线跃入纸箱 + 果冻挤压」阶段。
     */
    private fun stepBackupPackLeap(dtSec: Float) {
        beltScrollPx += dtSec * 26f * speedMultiplier
        phaseT = (phaseT + dtSec * speedMultiplier / 0.44f).coerceAtMost(1f)
        if (phaseT >= 0.72f && boxImpactT < 1f) {
            boxImpactT = (boxImpactT + dtSec * 3.0f * speedMultiplier).coerceAtMost(1f)
        }
        if (phaseT >= 1f) {
            phase = ChoreographyPhase.BACKUP_SEAL
            phaseT = 0f
        }
    }

    /**
     * 推进正向打包「四折耳闭合 -> 琥珀胶带星光 -> BLAKE3 盖章」阶段。
     */
    private fun stepBackupSeal(dtSec: Float) {
        beltScrollPx += dtSec * 20f * speedMultiplier
        if (boxImpactT in 0.001f..0.999f) {
            boxImpactT = (boxImpactT + dtSec * 3.0f * speedMultiplier).coerceAtMost(1f)
        }
        phaseT = (phaseT + dtSec * speedMultiplier / 0.46f).coerceAtMost(1f)
        if (phaseT >= 1f) {
            phase = ChoreographyPhase.BACKUP_DISPATCH
            phaseT = 0f
        }
    }

    /**
     * 推进正向打包「传送带发运 + 下只新空箱无缝重叠入场」阶段。
     */
    private fun stepBackupDispatch(dtSec: Float, items: List<ChoreographyItem>) {
        beltScrollPx += dtSec * 260f * speedMultiplier
        phaseT = (phaseT + dtSec * speedMultiplier / 0.36f).coerceAtMost(1f)
        if (phaseT >= 1f) {
            visuallyCompletedCount++
            currentIndex++
            if (currentIndex < items.size) {
                startItem(items[currentIndex])
            } else {
                phase = ChoreographyPhase.ALL_DONE
                phaseT = 1f
            }
        }
    }

    /**
     * 推进反向恢复「封箱入场 -> 撕胶带 -> 四折耳弹开」阶段。
     */
    private fun stepRestoreArriveUnseal(dtSec: Float) {
        beltScrollPx += dtSec * 140f * speedMultiplier * (1f - phaseT * 0.75f)
        phaseT = (phaseT + dtSec * speedMultiplier / 0.44f).coerceAtMost(1f)
        if (phaseT >= 1f) {
            phase = ChoreographyPhase.RESTORE_UNBOX_LEAP
            phaseT = 0f
            boxImpactT = 0.01f
        }
    }

    /**
     * 推进反向恢复「4×4×4 实心亚克力立方体从箱内弹跃落到左下角底座」阶段。
     */
    private fun stepRestoreUnboxLeap(dtSec: Float) {
        beltScrollPx += dtSec * 20f * speedMultiplier
        if (boxImpactT in 0.001f..0.999f) {
            boxImpactT = (boxImpactT + dtSec * 2.8f * speedMultiplier).coerceAtMost(1f)
        }
        phaseT = (phaseT + dtSec * speedMultiplier / 0.42f).coerceAtMost(1f)
        if (phaseT >= 1f) {
            phase = ChoreographyPhase.RESTORE_RECONSTRUCT
            phaseT = 0f
            emittedCount = 0
        }
    }

    /**
     * 推进反向恢复「立方体体素逐块剥离并沿抛物线向上重建 4×4 应用图标」阶段。
     */
    private fun stepRestoreReconstruct(dtSec: Float, itemCompleted: Boolean) {
        beltScrollPx += dtSec * 18f * speedMultiplier
        val targetUnpacked = if (itemCompleted) {
            phaseT = (phaseT + dtSec * speedMultiplier / 0.68f).coerceAtMost(1f)
            (phaseT * 64f).toInt().coerceIn(0, 64)
        } else {
            // 后台仍在还原当前应用时，先拆解前 48 块并保持呼吸等待。
            phaseT = (phaseT + dtSec * 0.45f).coerceAtMost(0.75f)
            (phaseT * 64f).toInt().coerceIn(0, 48)
        }

        val maxPerFrame = (4 * speedMultiplier).toInt().coerceIn(3, 10)
        var launched = 0
        while (emittedCount < targetUnpacked && launched < maxPerFrame) {
            // 从顶层到低层倒序剥离体素，视觉上像一层层抽出还原。
            val voxelIdx = 63 - emittedCount
            val cellIdx = voxelIdx % 16
            val color = cubeState.unlandVoxel(voxelIdx)
            val targetNorm = iconCellNormPosition(cellIdx)
            sliceSystem.emitReverseSlice(
                voxelIndex = voxelIdx,
                iconCellIndex = cellIdx,
                color = color,
                iconTargetNorm = targetNorm,
                speedMultiplier = speedMultiplier
            )
            emittedCount++
            launched++
        }

        if (itemCompleted && emittedCount >= 64 && !sliceSystem.hasActiveParticles()) {
            for (i in 0 until 16) iconCellAlpha[i] = 1f
            phase = ChoreographyPhase.RESTORE_HANDOFF
            phaseT = 0f
        }
    }

    /**
     * 推进反向恢复「空箱滑出 + 下一只封箱接续」阶段。
     */
    private fun stepRestoreHandoff(dtSec: Float, items: List<ChoreographyItem>) {
        beltScrollPx += dtSec * 220f * speedMultiplier
        phaseT = (phaseT + dtSec * speedMultiplier / 0.30f).coerceAtMost(1f)
        if (phaseT >= 1f) {
            visuallyCompletedCount++
            currentIndex++
            if (currentIndex < items.size) {
                startItem(items[currentIndex])
            } else {
                phase = ChoreographyPhase.ALL_DONE
                phaseT = 1f
            }
        }
    }

    /**
     * 计算顶部居中 4×4 图标网格中第 [cellIdx] 个像素格在舞台中的归一化坐标。
     */
    private fun iconCellNormPosition(cellIdx: Int): Offset {
        val col = cellIdx % 4
        val row = cellIdx / 4
        val gridCenterX = 0.50f
        val gridCenterY = 0.17f
        val cellStepX = 0.036f
        val cellStepY = 0.048f
        return Offset(
            x = gridCenterX + (col - 1.5f) * cellStepX,
            y = gridCenterY + (row - 1.5f) * cellStepY
        )
    }

    /**
     * 将真实 4×4 图标 ARGB 列表转为 16 色 Compose [Color] 列表；缺失时回退至应用高亮色板。
     */
    private fun resolveIconGridColors(grid: List<Int>, accents: List<Int>): List<Color> {
        if (grid.size >= 16) {
            return List(16) { idx ->
                val c = Color(grid[idx])
                c.copy(alpha = 1f)
            }
        }
        val fallback = if (accents.isNotEmpty()) {
            accents.map { Color(it).copy(alpha = 1f) }
        } else {
            AcrylicVoxelCubeState.DEFAULT_PALETTE
        }
        return List(16) { idx -> fallback[idx % fallback.size] }
    }
}
