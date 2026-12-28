package io.cratebackup.app.ui.animation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.ui.theme.CrateColors
import kotlin.math.exp

/**
 * 大小应用双轨分流阈值（100MB）：小于该体积的应用在打包舞台中走上方 3 路「并行快车道」，
 * 大于等于该体积的应用走主线重型工位，与后台双轨并发调度器严格对齐。
 */
const val FAST_LANE_SIZE_THRESHOLD_BYTES: Long = 100L * 1024L * 1024L

/**
 * 工坊 2.5D 流水线工厂编排方向。
 */
enum class ChoreographyDirection {
    /** 正向打包流水线：真实图标 4×4 切片 -> 实心亚克力立方体 -> 跃入纸箱 -> 封箱盖章 -> 出库。 */
    BACKUP,

    /** 反向恢复流水线：已封纸箱入场 -> 撕胶开盖 -> 亚克力立方体跃出 -> 切片向上飞回重建 4×4 图标 -> 空箱回收。 */
    RESTORE,

    /** 纸箱质检流水线：已封纸箱滑入 -> 穿过 BLAKE3 蓝青色 X 光扫描门架透视校验 -> 盖绿色 VERIFIED 或红色 CORRUPTED 章分流出库。 */
    VERIFY
}

/**
 * 2.5D 舞台单个扩展媒体视觉帧（用于相册照片/视频的模糊缩略图轮换与实时 4×4 色块驱动）。
 *
 * 由外层 Compose 界面提前将 Android `Bitmap` 转为 [ImageBitmap] 后注入，保证舞台 `withFrameNanos`
 * 帧循环与 Canvas 绘制期间零位图转换和零堆内存分配。
 *
 * @property imageBitmap 隐私模糊处理后的缩略图位图；非媒体类型、开关关闭或尚未解压出媒体时为 `null`。
 * @property pixelGrid 从该帧提取的 4×4（16 格行优先）不透明 ARGB 像素色阵。
 * @property isVideo 该帧是否来自视频关键帧（用于在预览框右下角绘制播放三角角标）。
 * @property sourceLabel 可选的帧来源语义标签。
 */
data class ChoreographyVisualFrame(
    val imageBitmap: ImageBitmap? = null,
    val pixelGrid: List<Int> = emptyList(),
    val isVideo: Boolean = false,
    val sourceLabel: String = ""
)

/**
 * 编排队列中的单个应用/归档/扩展数据视觉任务项。
 *
 * @property key 唯一键（打包应用为 `app.appKey`，打包扩展数据为 `"0:ext.<type>"`，恢复或校验时为 `archive.id`）。
 * @property label 展示名称。
 * @property iconPixelGrid 真实应用图标或扩展数据专属 4×4（16 色）ARGB 像素网格。
 * @property accentColors 备用应用或扩展数据高亮色板。
 * @property isFastLane 是否归属于 `<100MB` 小应用并行快车道（默认 `false` 以保持向后兼容）。
 * @property extendedDataType 若为扩展数据项，指示对应的 [ExtendedDataType]；普通应用为 `null`。
 * @property isVideo 是否为视频类媒体项（用于在预览框右下角叠加播放角标）。
 * @property visualFrames 可选的多张隐私模糊缩略图视觉帧列表，在切片与重建阶段自动平滑轮换。
 */
data class ChoreographyItem(
    val key: String,
    val label: String,
    val iconPixelGrid: List<Int>,
    val accentColors: List<Int>,
    val isFastLane: Boolean = false,
    val extendedDataType: ExtendedDataType? = null,
    val isVideo: Boolean = false,
    val visualFrames: List<ChoreographyVisualFrame> = emptyList()
)

/**
 * 多工位流水线工厂编排机的细粒度视觉阶段。
 */
enum class ChoreographyPhase {
    /** 队列尚未开始。 */
    IDLE,

    /** 打包：激光扫描顶部 4×4 真实图标并逐块抛入左下角实心亚克力立方体（切片台）。 */
    BACKUP_SLICE,

    /** 打包：完整 4×4×4 实心亚克力立方体抛物线跃入纸箱并触发果冻挤压（装箱台）。 */
    BACKUP_PACK_LEAP,

    /** 打包：四折耳合拢 -> 琥珀胶带拉合星光 -> BLAKE3 盖章（封箱盖章台）。 */
    BACKUP_SEAL,

    /** 打包：已封纸箱向右上方平滑出库，同时下一只新空箱自右侧候场位向左无缝滑入主工位（出库交接）。 */
    BACKUP_DISPATCH,

    /** 恢复：封好箱的纸箱滑入 -> 撕开琥珀胶带并弹开四片折耳（撕胶开盖工位）。 */
    RESTORE_ARRIVE_UNSEAL,

    /** 恢复：4×4×4 实心亚克力立方体从箱内弹跃而出落到左下角底座（弹跃拆箱工位）。 */
    RESTORE_UNBOX_LEAP,

    /** 恢复：体素从立方体逐块剥离并沿抛物线向上飞入 4×4 图标框重建应用图标（图标拼回工位）。 */
    RESTORE_RECONSTRUCT,

    /** 恢复：空箱向右上方滑出回收，下一只待恢复封箱从右侧候场位向左无缝接续入场（空箱回收交接）。 */
    RESTORE_HANDOFF,

    /** 质检：已封纸箱沿传送带滑入 BLAKE3 X 光扫描门架前方（待检入库工位）。 */
    VERIFY_ARRIVE,

    /** 质检：纸箱缓慢穿过 BLAKE3 蓝青色 X 光扫描门架，箱体半透明透视内部体素块逐层校验。 */
    VERIFY_XRAY_SCAN,

    /** 质检：校验通过盖绿色「VERIFIED」印章并沿主线滑出，损坏则盖红色「CORRUPTED」警示章并分流标记。 */
    VERIFY_STAMP_DISPATCH,

    /** 队列全部视觉编排已完成并静止收敛。 */
    ALL_DONE
}

/**
 * 并行快车道单条通道的复用动画槽位（零逐帧堆分配）。
 *
 * 用于在正向打包模式下同时展示最多 3 个 `<100MB` 小应用迷你纸箱并行封箱、盖章与出库。
 *
 * @property laneIndex 通道编号（`0..2`）。
 * @property active 当前通道是否正在执行动画。
 * @property itemKey 当前绑定应用的唯一键。
 * @property label 当前绑定应用的显示名称。
 * @property progress 当前动画归一化进度（`0f..1f`）。
 * @property durationSec 完整走完快车道所需基础时长（秒）。
 * @property isFailed 后端是否已判定该项失败。
 * @property accentColor 迷你纸箱内微缩体素的主色调。
 * @property secondaryColor 迷你纸箱内微缩体素的次色调。
 * @property batchCount 本槽位合并演示的小应用数量（高速突增时动态合并，常规为 `1`）。
 * @property batchSucceededCount 本槽位合并项中已成功打包的数量（用于精确统计「已封箱」）。
 * @property batchFailedCount 本槽位合并项中失败的数量（绝不计入「已封箱」）。
 */
class FastLaneSlot(
    val laneIndex: Int,
    var active: Boolean = false,
    var itemKey: String = "",
    var label: String = "",
    var progress: Float = 0f,
    var durationSec: Float = 0.72f,
    var isFailed: Boolean = false,
    var accentColor: Color = CrateColors.AcrylicCyan,
    var secondaryColor: Color = CrateColors.TapeAmber,
    var batchCount: Int = 1,
    var batchSucceededCount: Int = 0,
    var batchFailedCount: Int = 0
)

/**
 * 主线出库口正在滑出的已处理纸箱复用槽位（零逐帧堆分配）。
 *
 * 实现多工位同屏视觉连续性：当上一只纸箱交接给本槽位继续滑向右端出库口时，
 * 主工位已立即切入下一只纸箱的切片/拆箱/扫描流程，呈现真正的工业流水线工厂。
 *
 * @property active 当前是否有纸箱正在滑出出库口。
 * @property progress 出库滑行进度（`0f..1f`）。
 * @property sealed 纸箱是否处于封箱态（打包/质检为 `true`，恢复空箱回收为 `false`）。
 * @property stampIsCorrupted 是否盖有红色「CORRUPTED」警示章（仅质检损坏分流时为 `true`）。
 * @property divertDown 损坏件是否沿分流斜坡向下偏移。
 * @property showStamp 已封箱的离场纸箱是否有可展示的检验结果；未确认项以无印章纸箱离场。
 */
class OutgoingBoxSlot(
    var active: Boolean = false,
    var progress: Float = 0f,
    var sealed: Boolean = true,
    var stampIsCorrupted: Boolean = false,
    var divertDown: Boolean = false,
    var showStamp: Boolean = true
)

/**
 * 生产-消费解耦的多工位流水线工厂编排状态机。
 *
 * 设计要点：
 * - 后端 Rust 引擎与双轨并发调度器以 100% 原生满速执行，前端状态机在 `withFrameNanos` 中
 *   以指数平滑动态倍速（`1.0x..2.6x`）消费队列，避免生硬跳帧或卡死。
 * - **多工位同屏流水线**：通过 [outgoingBox] 承接上一只出库纸箱，同时主工位处理当前纸箱、
 *   右侧候场排队工位静止预显下一只待入场纸箱，彻底让出左侧空间给 4×4×4 亚克力立方体底座。
 * - **大小应用双轨映射**：打包模式下，`isFastLane = true` 的小应用自动分配至最多 3 条并行快车道
 *   [fastLaneSlots]，`isFastLane = false` 的大应用走主线重型工位；纯小应用批次也会流畅走完并收敛。
 * - **三模式统一复用**：同时支持 [ChoreographyDirection.BACKUP]、[ChoreographyDirection.RESTORE]
 *   与 [ChoreographyDirection.VERIFY]（BLAKE3 X 光透视质检）。
 * - **零空闲功耗**：全部主线、快车道、出库纸箱与粒子收敛后，[isSettled] 返回 `true` 通知舞台退出帧循环。
 *
 * @property direction 编排方向（正向打包、反向恢复或完整性校验）。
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

    /** `<100MB` 小应用 3 路并行快车道预分配槽位数组。 */
    val fastLaneSlots: Array<FastLaneSlot> = Array(FAST_LANE_CAPACITY) { FastLaneSlot(laneIndex = it) }

    /** 右侧出库口正在滑出的上一只主线纸箱槽位（实现多箱同屏连续推进）。 */
    val outgoingBox: OutgoingBoxSlot = OutgoingBoxSlot()

    /** 当前正在主线视觉演示的原始队列索引（无主线项时指向最后一个索引或越界）。 */
    var currentIndex: Int = 0
        private set

    /** 已完成全部视觉编排的应用/归档总数（含成功与失败，用于质检已检数与队列进度收尾）。 */
    var visuallyCompletedCount: Int = 0
        private set

    /** 已成功完成视觉封箱/拆箱的应用总数（严格仅统计成功项，绝不包含失败项）。 */
    var visuallySucceededCount: Int = 0
        private set

    /** 已在视觉队列中消费完毕的失败/损坏项数量。 */
    var visuallyFailedCount: Int = 0
        private set

    /** 当前主线视觉编排阶段。 */
    var phase: ChoreographyPhase = ChoreographyPhase.IDLE
        private set

    /** 当前阶段归一化进度（`0f..1f`）。 */
    var phaseT: Float = 0f
        private set

    /** 当前经过指数阻尼平滑后的主线动态播放倍速（`1.0f..8.0f`，解除旧版 2.6x 硬上限）。 */
    var speedMultiplier: Float = 1f
        private set

    /** 当前快车道小应用专属动态播放倍速（`1.0f..10.0f`，用于 20-60+ apps/s 突增时平滑追赶）。 */
    var fastSpeedMultiplier: Float = 1f
        private set

    /** 舞台全局累计活跃秒数。 */
    var elapsedSec: Float = 0f
        private set

    /** 主传送带累计滚动像素位移。 */
    var beltScrollPx: Float = 0f
        private set

    /** 快车道顶部轨道累计滚动像素位移。 */
    var fastBeltScrollPx: Float = 0f
        private set

    /** 纸箱接住/弹射立方体后的果冻挤压余震计时（`0f..1f`）。 */
    var boxImpactT: Float = 0f
        private set

    /** 当前批次是否包含快车道小应用项（用于舞台决定是否展示顶部并行快车道轨道）。 */
    var hasFastLaneItems: Boolean = false
        private set

    /** 右侧候场排队工位是否还有下一只等待滑入主工位的主线纸箱。 */
    var hasNextMainItem: Boolean = false
        private set

    /** 质检模式下当前主线纸箱是否被后端判定为损坏（`true` 时触发红色 CORRUPTED 章与分流）。 */
    var currentItemCorrupted: Boolean = false
        private set

    /** 质检模式下 X 光扫描当前归一化进度（`0f..1f`，用于透视门架与体素逐层高亮）。 */
    var xrayScanProgress: Float = 0f
        private set

    /** 当前主线任务项正在展示的隐私模糊缩略图位图（无缩略图时为 `null`）。 */
    var currentVisualBitmap: ImageBitmap? = null
        private set

    /** 当前主线任务项或当前视觉帧是否为视频类型（用于绘制播放角标）。 */
    var currentIsVideo: Boolean = false
        private set

    /** 当前主线任务项的扩展数据类型（普通应用为 `null`）。 */
    var currentExtendedType: ExtendedDataType? = null
        private set

    /** 当前主线任务项的显示名称（用于舞台顶部扩展数据类别提示）。 */
    var currentItemLabel: String = ""
        private set

    /** 当前主线多帧视觉轮换的帧索引（`0..visualFrames.lastIndex`）。 */
    var currentVisualFrameIndex: Int = 0
        private set

    /** 当前主线任务项可用的视觉帧总数。 */
    var currentVisualFrameCount: Int = 0
        private set

    /** 多张模糊缩略图自动轮换的累计计时器（秒）。 */
    private var frameCarouselElapsedSec: Float = 0f

    /** 已绑定到当前主线项的视觉帧列表引用，用于检测后台异步采样或解压后的动态更新。 */
    private var boundVisualFramesRef: List<ChoreographyVisualFrame>? = null

    /** 主线待处理项在 `items` 中的索引序列。 */
    private var mainItemIndices: IntArray = IntArray(0)

    /** 当前主线处理到 [mainItemIndices] 的游标位置。 */
    private var mainCursor: Int = 0

    /** 主线已视觉完成的数量（含成功与失败）。 */
    private var mainCompletedCount: Int = 0

    /** 主线已视觉完成且成功的项数。 */
    private var mainSucceededCount: Int = 0

    /** 主线已视觉完成且失败的项数。 */
    private var mainFailedCount: Int = 0

    /** 快车道待处理项在 `items` 中的索引序列。 */
    private var fastItemIndices: IntArray = IntArray(0)

    /** 快车道各项的乱序派发状态表（0=待派发，1=在途槽位中，2=已完成/已合并消费）。 */
    private var fastItemStates: ByteArray = ByteArray(0)

    /** 快车道已视觉完成的总数量（含成功与失败）。 */
    private var fastCompletedCount: Int = 0

    /** 快车道已视觉完成且成功的项数。 */
    private var fastSucceededCount: Int = 0

    /** 快车道已视觉完成且失败的项数。 */
    private var fastFailedCount: Int = 0

    /** 已完成分组缓存对应的队列规模与首尾键签名，避免逐帧重复分配分组数组。 */
    private var cachedPartitionSize: Int = -1
    private var cachedFirstKey: String? = null
    private var cachedLastKey: String? = null

    /** 当前应用已发射的正向/反向切片计数（`0..64`）。 */
    private var emittedCount: Int = 0

    /** 当前主线已绑定的视觉应用键。 */
    private var boundItemKey: String? = null

    /** 是否处于跳过动画完成态。 */
    private var skipped: Boolean = false

    /**
     * 获取当前视觉活跃的应用/归档唯一键（用于顶部队列轮播自动滚动与高亮）。
     *
     * 优先返回主线活跃项；若当前仅快车道在运行，则返回首条活跃快车道项的键。
     *
     * @param items 本批次全部视觉任务项。
     * @return 当前活跃项唯一键；空闲或全部完成时返回 `null`。
     */
    fun currentVisualKey(items: List<ChoreographyItem>): String? {
        if (phase == ChoreographyPhase.ALL_DONE) return null
        if (phase != ChoreographyPhase.IDLE && mainCursor < mainItemIndices.size) {
            return items.getOrNull(mainItemIndices[mainCursor])?.key
        }
        for (i in 0 until FAST_LANE_CAPACITY) {
            val slot = fastLaneSlots[i]
            if (slot.active) return slot.itemKey
        }
        return null
    }

    /**
     * 查询当前快车道中正在同步运行的迷你纸箱数量（`0..3`）。
     *
     * @return 当前活跃快车道数量。
     */
    fun activeFastLaneCount(): Int {
        var count = 0
        for (i in 0 until FAST_LANE_CAPACITY) {
            if (fastLaneSlots[i].active) count++
        }
        return count
    }

    /**
     * 查询当前批次是否包含主线重型工位任务项（`>=100MB` 大应用或扩展数据，或恢复/质检全量项）。
     *
     * 纯 `<100MB` 小应用打包批次返回 `false`，舞台可据此隐藏闲置主纸箱与空体素底座。
     *
     * @return 若存在至少一个主线项返回 `true`，否则返回 `false`。
     */
    fun hasMainItems(): Boolean = mainItemIndices.isNotEmpty()

    /**
     * 判断当前编排机是否已全部静止收敛（用于暂停 `withFrameNanos` 实现零空闲唤醒功耗）。
     *
     * 只要本批次仍存在未完成的视觉项（无论主线还是快车道）或仍在播放的动画元素，均返回 `false`，
     * 防止帧循环在等待后端下一批完成事件前提前退出。
     *
     * @return 若主线、快车道、出库纸箱、切片粒子与体素弹跳均已静止返回 `true`。
     */
    fun isSettled(): Boolean {
        val hasAnyItems = mainItemIndices.isNotEmpty() || fastItemIndices.isNotEmpty()
        if (hasAnyItems && phase != ChoreographyPhase.ALL_DONE) return false
        if (phase != ChoreographyPhase.IDLE && phase != ChoreographyPhase.ALL_DONE) return false
        if (activeFastLaneCount() > 0) return false
        if (outgoingBox.active) return false
        if (sliceSystem.hasActiveParticles()) return false
        if (cubeState.hasSettlingPop()) return false
        if (boxImpactT in 0.001f..0.999f) return false
        return true
    }

    /**
     * 立即跳过剩余视觉编排队列，清空在途快车道与出库纸箱并直达平稳完成态。
     *
     * @param totalItems 队列总项数。
     */
    fun skipToComplete(totalItems: Int) {
        skipToCompleteInternal(
            totalItems = totalItems,
            succeededItems = totalItems,
            failedItems = 0
        )
    }

    /**
     * 立即跳过剩余视觉编排队列，按后端真实成功/失败集合精确同步「已封箱」与「失败」计数并直达静止完成态。
     *
     * @param items 本批次全部视觉任务项。
     * @param completedKeys 后端已成功完成的任务键集合。
     * @param failedKeys 后端已失败的任务键集合。
     */
    fun skipToComplete(
        items: List<ChoreographyItem>,
        completedKeys: Set<String>,
        failedKeys: Set<String>
    ) {
        var succeeded = 0
        var failed = 0
        for (i in items.indices) {
            val k = items[i].key
            if (k in failedKeys) {
                failed++
            } else if (k in completedKeys) {
                succeeded++
            }
        }
        skipToCompleteInternal(
            totalItems = items.size,
            succeededItems = succeeded,
            failedItems = failed
        )
    }

    /**
     * 执行跳过动画的内部状态重置与精确计数收口。
     *
     * @param totalItems 队列总项数。
     * @param succeededItems 精确成功项数（不包含失败与取消项）。
     * @param failedItems 精确失败项数。
     */
    private fun skipToCompleteInternal(
        totalItems: Int,
        succeededItems: Int,
        failedItems: Int
    ) {
        skipped = true
        visuallyCompletedCount = totalItems
        visuallySucceededCount = succeededItems.coerceIn(0, totalItems)
        visuallyFailedCount = failedItems.coerceIn(0, totalItems)
        mainCompletedCount = mainItemIndices.size
        fastCompletedCount = fastItemIndices.size
        mainCursor = mainItemIndices.size
        for (i in fastItemStates.indices) {
            fastItemStates[i] = FAST_STATE_DONE
        }
        currentIndex = totalItems
        hasNextMainItem = false
        phase = ChoreographyPhase.ALL_DONE
        phaseT = 1f
        boxImpactT = 1f
        xrayScanProgress = 1f
        currentVisualBitmap = null
        currentVisualFrameCount = 0
        currentVisualFrameIndex = 0
        boundVisualFramesRef = null
        outgoingBox.active = false
        outgoingBox.progress = 1f
        for (i in 0 until FAST_LANE_CAPACITY) {
            fastLaneSlots[i].active = false
            fastLaneSlots[i].progress = 1f
            fastLaneSlots[i].batchCount = 1
            fastLaneSlots[i].batchSucceededCount = 0
            fastLaneSlots[i].batchFailedCount = 0
        }
        sliceSystem.reset()
        when (direction) {
            ChoreographyDirection.RESTORE -> {
                for (i in 0 until 16) iconCellAlpha[i] = 1f
                cubeState.reset()
            }

            ChoreographyDirection.VERIFY -> {
                for (i in 0 until 16) iconCellAlpha[i] = 1f
                cubeState.reset()
            }

            ChoreographyDirection.BACKUP -> {
                for (i in 0 until 16) iconCellAlpha[i] = 0.2f
                cubeState.reset()
            }
        }
    }

    /**
     * 推进一帧多工位流水线工厂与双轨快车道物理编排。
     *
     * @param dtSec 帧间隔（秒）。
     * @param items 本批次全部待演示视觉项。
     * @param completedKeys 后端已完成的任务键集合（质检模式下为校验通过集合）。
     * @param failedKeys 后端已失败的任务键集合（质检模式下为损坏归档集合，避免队列卡死）。
     * @param liveChunkIndex 后端正在处理的实时切片进度（`0..64`）。
     * @param liveActiveKey 后端当前正在处理的主线活跃任务键。
     * @param isEngineFinished 后端是否已全部执行完毕。
     * @param skipRequested 用户是否触发了「跳过动画」。
     * @param liveActiveFastKeys 后端快车道线程池当前正在并发打包的小应用键集合（用于优先派发活跃项）。
     * @param neutralTerminalKeys 已结束但没有通过或损坏结论的项，例如待确认安装、认证失败和读取失败。
     */
    fun step(
        dtSec: Float,
        items: List<ChoreographyItem>,
        completedKeys: Set<String>,
        failedKeys: Set<String> = emptySet(),
        liveChunkIndex: Int,
        liveActiveKey: String?,
        isEngineFinished: Boolean,
        skipRequested: Boolean,
        liveActiveFastKeys: Set<String> = emptySet(),
        neutralTerminalKeys: Set<String> = emptySet()
    ) {
        if (items.isEmpty()) {
            phase = if (isEngineFinished) ChoreographyPhase.ALL_DONE else ChoreographyPhase.IDLE
            hasFastLaneItems = false
            hasNextMainItem = false
            return
        }

        ensurePartitionCached(items)

        if (skipRequested && !skipped) {
            skipToComplete(items = items, completedKeys = completedKeys, failedKeys = failedKeys)
            return
        }

        if (phase == ChoreographyPhase.ALL_DONE && activeFastLaneCount() == 0 && !outgoingBox.active) {
            // 仅让残余弹跳收尾，收尾完毕后 isSettled() 返回 true 退出帧循环。
            if (boxImpactT in 0.001f..0.999f) {
                boxImpactT = (boxImpactT + dtSec * 3.2f).coerceAtMost(1f)
            }
            cubeState.step(dtSec)
            return
        }

        elapsedSec += dtSec

        // 首次启动时，若存在主线项则启动首项主线编排。
        if (phase == ChoreographyPhase.IDLE && mainItemIndices.isNotEmpty() && mainCursor < mainItemIndices.size) {
            val firstIdx = mainItemIndices[mainCursor]
            currentIndex = firstIdx
            startMainItem(items[firstIdx], failedKeys)
        }

        // 计算后端积压数量（含已完成与已失败终态项）并指数平滑动态调整播放倍速（解除旧版 2.6x 硬上限）。
        val terminalCount = countTerminalItems(items, completedKeys, failedKeys, neutralTerminalKeys)
        val effectiveCompleted = if (isEngineFinished) items.size else terminalCount
        val backlog = (effectiveCompleted - visuallyCompletedCount).coerceAtLeast(0)
        val targetSpeed = when {
            backlog <= 1 -> 1.0f
            backlog == 2 -> 1.45f
            backlog == 3 -> 1.85f
            backlog in 4..5 -> 2.30f
            else -> (2.30f + (backlog - 5) * 0.25f).coerceAtMost(MAX_MAIN_SPEED_MULTIPLIER)
        }
        val smoothAlpha = if (dtSec > 0f) 1f - exp(-7.5f * dtSec) else 1f
        speedMultiplier += (targetSpeed - speedMultiplier) * smoothAlpha

        // 快车道独立计算自身积压倍速，保证小 APK 20-60+ apps/s 突增时平滑加速不掉队。
        val fastTerminalCount = countFastTerminalItems(items, completedKeys, failedKeys, isEngineFinished)
        val fastBacklog = (fastTerminalCount - fastCompletedCount).coerceAtLeast(0)
        val targetFastSpeed = when {
            fastBacklog <= 2 -> maxOf(1.0f, speedMultiplier)
            fastBacklog <= 5 -> maxOf(2.0f, speedMultiplier)
            else -> maxOf(speedMultiplier, (2.2f + (fastBacklog - 5) * 0.35f).coerceAtMost(MAX_FAST_SPEED_MULTIPLIER))
        }
        fastSpeedMultiplier += (targetFastSpeed - fastSpeedMultiplier) * smoothAlpha

        // 1. 推进右侧出库口正在滑出的上一只主线纸箱（与当前主工位同屏并发推进）。
        stepOutgoingBox(dtSec)

        // 2. 推进 `<100MB` 小应用 3 路并行快车道（支持乱序派发与高吞吐批量合并封箱）。
        if (direction == ChoreographyDirection.BACKUP && fastItemIndices.isNotEmpty()) {
            stepFastLanes(
                dtSec = dtSec,
                items = items,
                completedKeys = completedKeys,
                failedKeys = failedKeys,
                liveActiveKey = liveActiveKey,
                liveActiveFastKeys = liveActiveFastKeys,
                isEngineFinished = isEngineFinished,
                fastBacklog = fastBacklog
            )
        }

        // 3. 推进主线重型工位（大应用打包 / 全量恢复 / 全量 X 光质检）。
        val mainFinished = mainCursor >= mainItemIndices.size
        if (!mainFinished) {
            val itemIdx = mainItemIndices[mainCursor]
            currentIndex = itemIdx
            val item = items[itemIdx]
            if (boundItemKey != item.key) {
                startMainItem(item, failedKeys)
            } else {
                // 同一主线项在打包采样完成或恢复解压出媒体后，实时同步最新视觉帧并驱动多图轮换。
                syncAndRotateVisualFrames(dtSec = dtSec, item = item)
            }
            hasNextMainItem = mainCursor + 1 < mainItemIndices.size

            val itemCompletedByBackend = isEngineFinished ||
                item.key in completedKeys ||
                item.key in failedKeys ||
                item.key in neutralTerminalKeys
            if (item.key in failedKeys) {
                currentItemCorrupted = true
            }

            when (phase) {
                ChoreographyPhase.BACKUP_SLICE -> stepBackupSlice(
                    dtSec = dtSec,
                    itemCompleted = itemCompletedByBackend,
                    liveChunk = if (liveActiveKey == item.key) liveChunkIndex else 0
                )

                ChoreographyPhase.BACKUP_PACK_LEAP -> stepBackupPackLeap(dtSec)
                ChoreographyPhase.BACKUP_SEAL -> stepBackupSeal(dtSec)
                ChoreographyPhase.BACKUP_DISPATCH -> stepBackupDispatch(
                    dtSec = dtSec,
                    items = items,
                    completedKeys = completedKeys,
                    failedKeys = failedKeys
                )

                ChoreographyPhase.RESTORE_ARRIVE_UNSEAL -> stepRestoreArriveUnseal(dtSec)
                ChoreographyPhase.RESTORE_UNBOX_LEAP -> stepRestoreUnboxLeap(dtSec)
                ChoreographyPhase.RESTORE_RECONSTRUCT -> stepRestoreReconstruct(
                    dtSec = dtSec,
                    itemCompleted = itemCompletedByBackend
                )

                ChoreographyPhase.RESTORE_HANDOFF -> stepRestoreHandoff(
                    dtSec = dtSec,
                    items = items,
                    completedKeys = completedKeys,
                    failedKeys = failedKeys
                )

                ChoreographyPhase.VERIFY_ARRIVE -> stepVerifyArrive(dtSec)
                ChoreographyPhase.VERIFY_XRAY_SCAN -> stepVerifyXrayScan(
                    dtSec = dtSec,
                    itemCompleted = itemCompletedByBackend
                )

                ChoreographyPhase.VERIFY_STAMP_DISPATCH -> stepVerifyStampDispatch(
                    dtSec = dtSec,
                    items = items,
                    completedKeys = completedKeys,
                    failedKeys = failedKeys
                )

                ChoreographyPhase.IDLE, ChoreographyPhase.ALL_DONE -> Unit
            }
        } else {
            hasNextMainItem = false
        }

        // 4. 推进双向飞行切片与体素弹跳。
        sliceSystem.step(dtSec) { reverse, voxelIdx, iconCellIdx, color ->
            if (!reverse) {
                cubeState.landVoxel(voxelIdx, color)
            } else {
                iconCellAlpha[iconCellIdx] = (iconCellAlpha[iconCellIdx] + 0.26f).coerceAtMost(1f)
            }
        }
        cubeState.step(dtSec)

        // 5. 汇总双轨视觉完成计数（严格区分成功数与失败数），并判断是否全部收敛进入 ALL_DONE。
        visuallySucceededCount = (mainSucceededCount + fastSucceededCount).coerceAtMost(items.size)
        visuallyFailedCount = (mainFailedCount + fastFailedCount).coerceAtMost(items.size)
        visuallyCompletedCount = (mainCompletedCount + fastCompletedCount).coerceAtMost(items.size)
        val allMainDone = mainCompletedCount >= mainItemIndices.size
        val allFastDone = fastCompletedCount >= fastItemIndices.size && activeFastLaneCount() == 0
        if (allMainDone && allFastDone) {
            phase = ChoreographyPhase.ALL_DONE
            phaseT = 1f
        }
    }

    /**
     * 缓存本批次任务项的主线/快车道分组索引，避免在 60/120fps 帧循环中重复分配数组。
     *
     * @param items 本批次全部视觉任务项。
     */
    private fun ensurePartitionCached(items: List<ChoreographyItem>) {
        val firstKey = items.firstOrNull()?.key
        val lastKey = items.lastOrNull()?.key
        if (cachedPartitionSize == items.size && cachedFirstKey == firstKey && cachedLastKey == lastKey) {
            return
        }
        cachedPartitionSize = items.size
        cachedFirstKey = firstKey
        cachedLastKey = lastKey

        if (direction != ChoreographyDirection.BACKUP) {
            // 恢复与完整性校验模式下，所有归档均走主线重型工位。
            mainItemIndices = IntArray(items.size) { it }
            fastItemIndices = IntArray(0)
            fastItemStates = ByteArray(0)
            hasFastLaneItems = false
        } else {
            var mainCount = 0
            var fastCount = 0
            for (i in items.indices) {
                if (items[i].isFastLane) fastCount++ else mainCount++
            }
            val mainArr = IntArray(mainCount)
            val fastArr = IntArray(fastCount)
            var m = 0
            var f = 0
            for (i in items.indices) {
                if (items[i].isFastLane) {
                    fastArr[f++] = i
                } else {
                    mainArr[m++] = i
                }
            }
            mainItemIndices = mainArr
            fastItemIndices = fastArr
            fastItemStates = ByteArray(fastCount) { FAST_STATE_PENDING }
            hasFastLaneItems = fastCount > 0
        }
    }

    /**
     * 统计后台已结束的任务项，供视觉队列按积压程度调节播放速度。
     *
     * @param items 本批次全部视觉任务项。
     * @param completedKeys 后端已成功完成的任务键集合。
     * @param failedKeys 后端已失败的任务键集合。
     * @param neutralTerminalKeys 已结束且不产生成功或损坏印章的任务键集合。
     * @return 已进入终态的任务项数量。
     */
    private fun countTerminalItems(
        items: List<ChoreographyItem>,
        completedKeys: Set<String>,
        failedKeys: Set<String>,
        neutralTerminalKeys: Set<String>
    ): Int {
        var count = 0
        for (i in items.indices) {
            val k = items[i].key
            if (k in completedKeys || k in failedKeys || k in neutralTerminalKeys) count++
        }
        return count
    }

    /**
     * 统计快车道中已被后端标记为终态（成功、失败或引擎已结束）的小应用数量。
     *
     * @param items 本批次全部视觉任务项。
     * @param completedKeys 后端已成功完成的任务键集合。
     * @param failedKeys 后端已失败的任务键集合。
     * @param isEngineFinished 后端是否已全部执行完毕。
     * @return 快车道中已达终态的任务项数量。
     */
    private fun countFastTerminalItems(
        items: List<ChoreographyItem>,
        completedKeys: Set<String>,
        failedKeys: Set<String>,
        isEngineFinished: Boolean
    ): Int {
        if (isEngineFinished) return fastItemIndices.size
        var count = 0
        for (i in fastItemIndices.indices) {
            val k = items[fastItemIndices[i]].key
            if (k in completedKeys || k in failedKeys) count++
        }
        return count
    }

    /**
     * 推进右侧出库口正在滑出的上一只主线纸箱动画。
     *
     * @param dtSec 帧间隔（秒）。
     */
    private fun stepOutgoingBox(dtSec: Float) {
        if (!outgoingBox.active) return
        // 从 0f 起以约 0.34s 完成出库尾段滑行，与主工位离场终点精确衔接且无跳变。
        outgoingBox.progress += dtSec * speedMultiplier / 0.34f
        if (outgoingBox.progress >= 1f) {
            outgoingBox.active = false
            outgoingBox.progress = 1f
        }
    }

    /**
     * 推进 `<100MB` 小应用 3 路并行快车道：支持乱序派发与高吞吐批量合并封箱。
     *
     * 调度策略：
     * 1. **优先派发已终态项（乱序完成）**：当列表中靠后的小应用先打包完成时立即分配空闲通道封箱，
     *    彻底避免靠前的慢速项阻塞整条快车道。
     * 2. **动态批量合并封箱**：当快车道已终态积压超过 `FAST_LANE_CAPACITY * 2` 时，单次迷你纸箱
     *    自动平滑合并至多 8 个同结果状态（同成功或同失败）的小应用，保证 20–60+ apps/s 突增时
     *    帧率丝滑且「已封箱」计数实时紧跟后端，同时绝不把失败项混入成功计数。
     *
     * @param dtSec 帧间隔（秒）。
     * @param items 本批次全部视觉任务项。
     * @param completedKeys 后端已完成任务键集合。
     * @param failedKeys 后端已失败任务键集合。
     * @param liveActiveKey 后端当前主线活跃任务键。
     * @param liveActiveFastKeys 后端当前快车道活跃任务键集合。
     * @param isEngineFinished 后端是否已全部结束。
     * @param fastBacklog 当前快车道已终态但尚未完成视觉演示的积压数量。
     */
    private fun stepFastLanes(
        dtSec: Float,
        items: List<ChoreographyItem>,
        completedKeys: Set<String>,
        failedKeys: Set<String>,
        liveActiveKey: String?,
        liveActiveFastKeys: Set<String>,
        isEngineFinished: Boolean,
        fastBacklog: Int
    ) {
        // 1. 尝试为所有空闲快车道按优先级（已终态 -> 后端活跃 -> 顺位待命）分配小应用。
        for (lane in 0 until FAST_LANE_CAPACITY) {
            val slot = fastLaneSlots[lane]
            if (slot.active) continue

            val pickedFastPos = pickNextFastItemPos(
                items = items,
                completedKeys = completedKeys,
                failedKeys = failedKeys,
                liveActiveKey = liveActiveKey,
                liveActiveFastKeys = liveActiveFastKeys,
                isEngineFinished = isEngineFinished
            )
            if (pickedFastPos < 0) break

            val item = items[fastItemIndices[pickedFastPos]]
            val pickedFailed = item.key in failedKeys
            val pickedSucceeded = !pickedFailed && item.key in completedKeys
            val pickedTerminal = isEngineFinished || pickedFailed || pickedSucceeded

            fastItemStates[pickedFastPos] = FAST_STATE_ACTIVE
            var batchTotal = 1
            var batchSucceeded = if (pickedSucceeded) 1 else 0
            var batchFailed = if (pickedFailed) 1 else 0

            // 高吞吐突发时，对已终态同结果小应用执行平滑批量合并，避免视觉队列远远落后于后端。
            if (pickedTerminal && fastBacklog > FAST_LANE_CAPACITY * 2) {
                val maxBurst = (fastBacklog / 6).coerceIn(1, MAX_FAST_COALESCE_BATCH)
                if (maxBurst > 1) {
                    var idx = pickedFastPos + 1
                    while (idx < fastItemIndices.size && batchTotal < maxBurst) {
                        if (fastItemStates[idx] == FAST_STATE_PENDING) {
                            val candKey = items[fastItemIndices[idx]].key
                            val candFailed = candKey in failedKeys
                            val candSucceeded = !candFailed && candKey in completedKeys
                            val candTerminal = isEngineFinished || candFailed || candSucceeded
                            if (candTerminal && candFailed == pickedFailed && candSucceeded == pickedSucceeded) {
                                fastItemStates[idx] = FAST_STATE_DONE
                                batchTotal++
                                if (candFailed) {
                                    batchFailed++
                                } else if (candSucceeded) {
                                    batchSucceeded++
                                }
                            }
                        }
                        idx++
                    }
                }
            }

            slot.active = true
            slot.itemKey = item.key
            slot.label = item.label
            slot.progress = 0f
            // 错开 3 条快车道的基础耗时，避免 3 只迷你箱完全机械同步显得僵硬。
            slot.durationSec = 0.64f + lane * 0.08f
            slot.isFailed = pickedFailed
            slot.batchCount = batchTotal
            slot.batchSucceededCount = batchSucceeded
            slot.batchFailedCount = batchFailed
            val palette = resolveIconGridColors(item.iconPixelGrid, item.accentColors)
            slot.accentColor = palette[0]
            slot.secondaryColor = palette[5]
        }

        // 2. 推进所有活跃快车道槽位。
        var anyActive = false
        for (lane in 0 until FAST_LANE_CAPACITY) {
            val slot = fastLaneSlots[lane]
            if (!slot.active) continue
            anyActive = true

            val itemDone = isEngineFinished ||
                slot.batchCount > 1 ||
                slot.itemKey in completedKeys ||
                slot.itemKey in failedKeys
            if (slot.itemKey in failedKeys) {
                slot.isFailed = true
            }

            if (itemDone) {
                slot.progress += dtSec * fastSpeedMultiplier / slot.durationSec
                if (slot.progress >= 1f) {
                    slot.active = false
                    slot.progress = 1f
                    markFastKeyDone(items, slot.itemKey)
                    if (slot.batchCount > 1) {
                        fastCompletedCount += slot.batchCount
                        fastSucceededCount += slot.batchSucceededCount
                        fastFailedCount += slot.batchFailedCount
                    } else {
                        fastCompletedCount++
                        if (slot.itemKey in failedKeys || slot.isFailed) {
                            fastFailedCount++
                        } else if (slot.itemKey in completedKeys) {
                            fastSucceededCount++
                        }
                    }
                    slot.batchCount = 1
                    slot.batchSucceededCount = 0
                    slot.batchFailedCount = 0
                }
            } else {
                // 后端仍在压缩该小应用时，迷你箱先滑至封箱位前保持等待（最多 0.56）。
                slot.progress = (slot.progress + dtSec * 0.9f).coerceAtMost(0.56f)
            }
        }

        if (anyActive) {
            fastBeltScrollPx += dtSec * 195f * fastSpeedMultiplier
        }
    }

    /**
     * 按「已终态优先 -> 后端活跃优先 -> 首个待命项兜底」的乱序策略，选取下一个待派发快车道项的位置。
     *
     * @param items 本批次全部视觉任务项。
     * @param completedKeys 后端已成功完成的任务键集合。
     * @param failedKeys 后端已失败的任务键集合。
     * @param liveActiveKey 后端当前主线活跃任务键。
     * @param liveActiveFastKeys 后端当前快车道活跃任务键集合。
     * @param isEngineFinished 后端是否已全部结束。
     * @return 在 [fastItemIndices] 中的下标；若无待派发项则返回 `-1`。
     */
    private fun pickNextFastItemPos(
        items: List<ChoreographyItem>,
        completedKeys: Set<String>,
        failedKeys: Set<String>,
        liveActiveKey: String?,
        liveActiveFastKeys: Set<String>,
        isEngineFinished: Boolean
    ): Int {
        var firstActivePos = -1
        var firstPendingPos = -1
        for (i in fastItemIndices.indices) {
            if (fastItemStates[i] != FAST_STATE_PENDING) continue
            if (firstPendingPos < 0) firstPendingPos = i
            val key = items[fastItemIndices[i]].key
            if (isEngineFinished || key in completedKeys || key in failedKeys) {
                return i
            }
            if (firstActivePos < 0 && (key in liveActiveFastKeys || key == liveActiveKey)) {
                firstActivePos = i
            }
        }
        if (firstActivePos >= 0) return firstActivePos
        return firstPendingPos
    }

    /**
     * 将快车道指定键的状态标记为已完成，防止后续重复派发。
     *
     * @param items 本批次全部视觉任务项。
     * @param key 目标任务键。
     */
    private fun markFastKeyDone(items: List<ChoreographyItem>, key: String) {
        for (i in fastItemIndices.indices) {
            if (fastItemStates[i] == FAST_STATE_ACTIVE && items[fastItemIndices[i]].key == key) {
                fastItemStates[i] = FAST_STATE_DONE
                return
            }
        }
    }

    /**
     * 初始化主线队列中单个应用/归档的视觉状态与真实 4×4 图标颜色矩阵。
     *
     * @param item 待启动的主线视觉项。
     * @param failedKeys 后端已失败/已损坏键集合。
     */
    private fun startMainItem(item: ChoreographyItem, failedKeys: Set<String>) {
        boundItemKey = item.key
        emittedCount = 0
        phaseT = 0f
        boxImpactT = 0f
        xrayScanProgress = 0f
        frameCarouselElapsedSec = 0f
        currentVisualFrameIndex = 0
        boundVisualFramesRef = item.visualFrames
        currentItemCorrupted = item.key in failedKeys
        sliceSystem.reset()

        applyVisualFrame(item = item, frameIndex = 0, syncCubeColors = false)

        when (direction) {
            ChoreographyDirection.BACKUP -> {
                phase = ChoreographyPhase.BACKUP_SLICE
                cubeState.reset()
                for (i in 0 until 16) iconCellAlpha[i] = 1f
            }

            ChoreographyDirection.RESTORE -> {
                phase = ChoreographyPhase.RESTORE_ARRIVE_UNSEAL
                fillCubeFromCurrentIconColors()
                for (i in 0 until 16) iconCellAlpha[i] = 0.10f
            }

            ChoreographyDirection.VERIFY -> {
                phase = ChoreographyPhase.VERIFY_ARRIVE
                // 质检透视时直接预填满箱内 4×4×4 体素矩阵，供 X 光扫描门架逐层透视高亮。
                fillCubeFromCurrentIconColors()
                for (i in 0 until 16) iconCellAlpha[i] = 1f
            }
        }
    }

    /**
     * 同步主线当前项的动态视觉帧并在切片/重建阶段按固定节拍平滑轮换多张模糊缩略图。
     *
     * 当后台异步采样完成或恢复归档解压出真实媒体后，[item.visualFrames] 引用会发生变化；
     * 本方法会立即切换当前缩略图与 4×4 色块，并同步刷新 4×4×4 亚克力立方体体素配色。
     *
     * @param dtSec 帧间隔（秒）。
     * @param item 当前主线视觉任务项。
     */
    private fun syncAndRotateVisualFrames(dtSec: Float, item: ChoreographyItem) {
        val frames = item.visualFrames
        val inShowcasePhase = phase == ChoreographyPhase.BACKUP_SLICE ||
            phase == ChoreographyPhase.RESTORE_RECONSTRUCT
        val shouldSyncCube = inShowcasePhase ||
            phase == ChoreographyPhase.RESTORE_ARRIVE_UNSEAL ||
            phase == ChoreographyPhase.RESTORE_UNBOX_LEAP

        // 后台动态注入或清空视觉帧时，立即刷新当前帧与色阵，避免等待下一项。
        if (frames !== boundVisualFramesRef) {
            boundVisualFramesRef = frames
            val safeIdx = if (frames.isEmpty()) 0 else currentVisualFrameIndex.coerceIn(0, frames.lastIndex)
            applyVisualFrame(item = item, frameIndex = safeIdx, syncCubeColors = shouldSyncCube)
        }

        // 仅在切片与恢复重建阶段轮换多张模糊缩略图，使飞出切片与立方体色块随缩略图实时变化。
        if (inShowcasePhase && frames.size > 1) {
            frameCarouselElapsedSec += dtSec
            if (frameCarouselElapsedSec >= VISUAL_FRAME_ROTATE_INTERVAL_SEC) {
                frameCarouselElapsedSec -= VISUAL_FRAME_ROTATE_INTERVAL_SEC
                val nextIdx = (currentVisualFrameIndex + 1) % frames.size
                applyVisualFrame(item = item, frameIndex = nextIdx, syncCubeColors = true)
            }
        }
    }

    /**
     * 将指定索引的视觉帧零分配应用到当前主线状态（模糊位图、视频标识、4×4 色块及可选体素立方体着色）。
     *
     * @param item 当前主线任务项。
     * @param frameIndex 目标视觉帧索引。
     * @param syncCubeColors 是否同步更新 4×4×4 亚克力立方体体素颜色以响应当前缩略图色阵。
     */
    private fun applyVisualFrame(
        item: ChoreographyItem,
        frameIndex: Int,
        syncCubeColors: Boolean
    ) {
        val frames = item.visualFrames
        val frame = frames.getOrNull(frameIndex)
        currentVisualFrameIndex = if (frames.isEmpty()) 0 else frameIndex.coerceIn(0, frames.lastIndex)
        currentVisualFrameCount = frames.size
        currentVisualBitmap = frame?.imageBitmap
        currentIsVideo = (frame?.isVideo == true) || item.isVideo
        currentExtendedType = item.extendedDataType
        currentItemLabel = item.label

        val activeGrid = if (frame != null && frame.pixelGrid.size >= 16) {
            frame.pixelGrid
        } else {
            item.iconPixelGrid
        }
        applyIconGridColorsInPlace(grid = activeGrid, accents = item.accentColors)

        if (syncCubeColors) {
            // 原地刷新 64 枚体素色值，零分配使 4×4×4 亚克力立方体随轮换缩略图的真实 4×4 色块平滑变色。
            for (i in 0 until AcrylicVoxelCubeState.TOTAL_VOXELS) {
                cubeState.colors[i] = iconCellColors[i % 16]
            }
        }
    }

    /**
     * 使用当前 [iconCellColors] 16 色网格原地填满 4×4×4 亚克力立方体（零临时集合分配）。
     */
    private fun fillCubeFromCurrentIconColors() {
        val palette = ArrayList<Color>(16)
        for (i in 0 until 16) {
            palette.add(iconCellColors[i])
        }
        cubeState.fillFromIconGrid(palette, palette)
    }

    /**
     * 将 4×4 像素色阵或备用高亮色板原地写入 [iconCellColors]，彻底避免帧循环内堆分配。
     *
     * @param grid 16 格行优先 ARGB 整数色阵。
     * @param accents 备用高亮色板。
     */
    private fun applyIconGridColorsInPlace(grid: List<Int>, accents: List<Int>) {
        if (grid.size >= 16) {
            for (idx in 0 until 16) {
                iconCellColors[idx] = Color(grid[idx]).copy(alpha = 1f)
            }
            return
        }
        if (accents.isNotEmpty()) {
            val size = accents.size
            for (idx in 0 until 16) {
                iconCellColors[idx] = Color(accents[idx % size]).copy(alpha = 1f)
            }
            return
        }
        val defaults = AcrylicVoxelCubeState.DEFAULT_PALETTE
        for (idx in 0 until 16) {
            iconCellColors[idx] = defaults[idx % defaults.size]
        }
    }

    /**
     * 将当前刚完成主工位处理的纸箱交接至右侧出库口槽位，并无缝启动下一只主线纸箱。
     *
     * 计数口径严格区分成功与失败：仅当当前主线项键位于 [completedKeys] 且不在 [failedKeys] 时
     * 递增 [mainSucceededCount]，失败项计入 [mainFailedCount] 而绝不计入「已封箱」。
     *
     * @param items 本批次全部视觉项。
     * @param completedKeys 后端已成功完成的任务键集合。
     * @param failedKeys 后端已失败/已损坏键集合。
     * @param sealed 出库纸箱是否处于封箱态。
     * @param corrupted 出库纸箱是否带有红色损坏警示章。
     */
    private fun advanceMainItemWithOutgoing(
        items: List<ChoreographyItem>,
        completedKeys: Set<String>,
        failedKeys: Set<String>,
        sealed: Boolean,
        corrupted: Boolean
    ) {
        val finishedKey = items.getOrNull(mainItemIndices.getOrNull(mainCursor) ?: -1)?.key
        mainCompletedCount++
        if (finishedKey != null) {
            if (finishedKey in failedKeys || corrupted) {
                mainFailedCount++
            } else if (finishedKey in completedKeys) {
                mainSucceededCount++
            }
        }
        mainCursor++
        if (mainCursor < mainItemIndices.size) {
            // 将旧箱交接给右侧出库口槽位从 0f 起点继续平滑滑出，与主纸箱离场终点坐标严格对齐。
            outgoingBox.active = true
            outgoingBox.progress = 0f
            outgoingBox.sealed = sealed
            // 校验无法给出结论时只让纸箱离场；保留打包模式原有的封箱印章。
            outgoingBox.showStamp = direction != ChoreographyDirection.VERIFY ||
                corrupted || (finishedKey != null && finishedKey in completedKeys)
            outgoingBox.stampIsCorrupted = corrupted
            outgoingBox.divertDown = corrupted
            val nextIdx = mainItemIndices[mainCursor]
            currentIndex = nextIdx
            startMainItem(items[nextIdx], failedKeys)
        } else {
            hasNextMainItem = false
            // 若快车道也已全部结束，将在 step 尾部进入 ALL_DONE。
            phase = ChoreographyPhase.ALL_DONE
            phaseT = 1f
        }
    }

    /**
     * 推进正向打包「图标切片 -> 亚克力立方体」阶段（切片台）。
     */
    private fun stepBackupSlice(dtSec: Float, itemCompleted: Boolean, liveChunk: Int) {
        beltScrollPx += dtSec * 32f * speedMultiplier
        val targetChunks = if (itemCompleted) {
            phaseT = (phaseT + dtSec * speedMultiplier / 0.58f).coerceAtMost(1f)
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
     * 推进正向打包「实心亚克力立方体抛物线跃入纸箱 + 果冻挤压」阶段（装箱台）。
     */
    private fun stepBackupPackLeap(dtSec: Float) {
        beltScrollPx += dtSec * 36f * speedMultiplier
        phaseT = (phaseT + dtSec * speedMultiplier / 0.42f).coerceAtMost(1f)
        if (phaseT >= 0.72f && boxImpactT < 1f) {
            boxImpactT = (boxImpactT + dtSec * 3.0f * speedMultiplier).coerceAtMost(1f)
        }
        if (phaseT >= 1f) {
            phase = ChoreographyPhase.BACKUP_SEAL
            phaseT = 0f
        }
    }

    /**
     * 推进正向打包「四折耳闭合 -> 琥珀胶带星光 -> BLAKE3 盖章」阶段（封箱盖章台）。
     */
    private fun stepBackupSeal(dtSec: Float) {
        beltScrollPx += dtSec * 28f * speedMultiplier
        if (boxImpactT in 0.001f..0.999f) {
            boxImpactT = (boxImpactT + dtSec * 3.0f * speedMultiplier).coerceAtMost(1f)
        }
        phaseT = (phaseT + dtSec * speedMultiplier / 0.44f).coerceAtMost(1f)
        if (phaseT >= 1f) {
            phase = ChoreographyPhase.BACKUP_DISPATCH
            phaseT = 0f
        }
    }

    /**
     * 推进正向打包「传送带发运 + 下只新空箱切入」阶段（出库口）。
     *
     * @param dtSec 帧间隔（秒）。
     * @param items 本批次全部视觉任务项。
     * @param completedKeys 后端已成功完成的任务键集合。
     * @param failedKeys 后端已失败的任务键集合。
     */
    private fun stepBackupDispatch(
        dtSec: Float,
        items: List<ChoreographyItem>,
        completedKeys: Set<String>,
        failedKeys: Set<String>
    ) {
        beltScrollPx += dtSec * 260f * speedMultiplier
        phaseT = (phaseT + dtSec * speedMultiplier / 0.30f).coerceAtMost(1f)
        if (phaseT >= 1f) {
            advanceMainItemWithOutgoing(
                items = items,
                completedKeys = completedKeys,
                failedKeys = failedKeys,
                sealed = true,
                corrupted = currentItemCorrupted
            )
        }
    }

    /**
     * 推进反向恢复「封箱入场 -> 撕胶带 -> 四折耳弹开」阶段（撕胶开盖工位）。
     */
    private fun stepRestoreArriveUnseal(dtSec: Float) {
        beltScrollPx += dtSec * 145f * speedMultiplier * (1f - phaseT * 0.75f)
        phaseT = (phaseT + dtSec * speedMultiplier / 0.42f).coerceAtMost(1f)
        if (phaseT >= 1f) {
            phase = ChoreographyPhase.RESTORE_UNBOX_LEAP
            phaseT = 0f
            boxImpactT = 0.01f
        }
    }

    /**
     * 推进反向恢复「4×4×4 实心亚克力立方体从箱内弹跃落到左下角底座」阶段（弹跃拆箱工位）。
     */
    private fun stepRestoreUnboxLeap(dtSec: Float) {
        beltScrollPx += dtSec * 24f * speedMultiplier
        if (boxImpactT in 0.001f..0.999f) {
            boxImpactT = (boxImpactT + dtSec * 2.8f * speedMultiplier).coerceAtMost(1f)
        }
        phaseT = (phaseT + dtSec * speedMultiplier / 0.40f).coerceAtMost(1f)
        if (phaseT >= 1f) {
            phase = ChoreographyPhase.RESTORE_RECONSTRUCT
            phaseT = 0f
            emittedCount = 0
        }
    }

    /**
     * 推进反向恢复「立方体体素逐块剥离并沿抛物线向上重建 4×4 应用图标」阶段（图标拼回工位）。
     */
    private fun stepRestoreReconstruct(dtSec: Float, itemCompleted: Boolean) {
        beltScrollPx += dtSec * 22f * speedMultiplier
        val targetUnpacked = if (itemCompleted) {
            phaseT = (phaseT + dtSec * speedMultiplier / 0.64f).coerceAtMost(1f)
            (phaseT * 64f).toInt().coerceIn(0, 64)
        } else {
            // 后台仍在还原当前归档时，先拆解前 48 块并保持呼吸等待。
            phaseT = (phaseT + dtSec * 0.45f).coerceAtMost(0.75f)
            (phaseT * 64f).toInt().coerceIn(0, 48)
        }

        val maxPerFrame = (4 * speedMultiplier).toInt().coerceIn(3, 10)
        var launched = 0
        while (emittedCount < targetUnpacked && launched < maxPerFrame) {
            // 从顶层到底层倒序剥离体素，视觉上像一层层抽出还原。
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
     * 推进反向恢复「空箱滑出回收 + 下一只封箱接续」阶段（空箱回收口）。
     *
     * @param dtSec 帧间隔（秒）。
     * @param items 本批次全部视觉任务项。
     * @param completedKeys 后端已成功完成的任务键集合。
     * @param failedKeys 后端已失败的任务键集合。
     */
    private fun stepRestoreHandoff(
        dtSec: Float,
        items: List<ChoreographyItem>,
        completedKeys: Set<String>,
        failedKeys: Set<String>
    ) {
        beltScrollPx += dtSec * 225f * speedMultiplier
        phaseT = (phaseT + dtSec * speedMultiplier / 0.28f).coerceAtMost(1f)
        if (phaseT >= 1f) {
            advanceMainItemWithOutgoing(
                items = items,
                completedKeys = completedKeys,
                failedKeys = failedKeys,
                sealed = false,
                corrupted = currentItemCorrupted
            )
        }
    }

    /**
     * 推进质检模式「已封纸箱沿传送带滑入 X 光扫描门架」阶段。
     */
    private fun stepVerifyArrive(dtSec: Float) {
        beltScrollPx += dtSec * 155f * speedMultiplier * (1f - phaseT * 0.55f)
        phaseT = (phaseT + dtSec * speedMultiplier / 0.30f).coerceAtMost(1f)
        xrayScanProgress = 0f
        if (phaseT >= 1f) {
            phase = ChoreographyPhase.VERIFY_XRAY_SCAN
            phaseT = 0f
        }
    }

    /**
     * 推进质检模式「穿过 BLAKE3 蓝青色 X 光扫描门架，透视内部体素逐层校验」阶段。
     */
    private fun stepVerifyXrayScan(dtSec: Float, itemCompleted: Boolean) {
        beltScrollPx += dtSec * 42f * speedMultiplier
        if (itemCompleted) {
            phaseT = (phaseT + dtSec * speedMultiplier / 0.68f).coerceAtMost(1f)
        } else {
            // 后台仍在流式计算 BLAKE3 摘要时，扫描进度推进至 0.78 并维持 X 光扫频呼吸感。
            phaseT = (phaseT + dtSec * 0.55f).coerceAtMost(0.78f)
        }
        xrayScanProgress = phaseT
        if (itemCompleted && phaseT >= 1f) {
            phase = ChoreographyPhase.VERIFY_STAMP_DISPATCH
            phaseT = 0f
            boxImpactT = 0.01f
        }
    }

    /**
     * 推进质检模式「盖绿色 VERIFIED 或红色 CORRUPTED 章并沿主线/分流滑出」阶段。
     *
     * @param dtSec 帧间隔（秒）。
     * @param items 本批次全部视觉任务项。
     * @param completedKeys 后端已判定校验通过的任务键集合。
     * @param failedKeys 后端已判定损坏的任务键集合。
     */
    private fun stepVerifyStampDispatch(
        dtSec: Float,
        items: List<ChoreographyItem>,
        completedKeys: Set<String>,
        failedKeys: Set<String>
    ) {
        if (boxImpactT in 0.001f..0.999f) {
            boxImpactT = (boxImpactT + dtSec * 3.0f * speedMultiplier).coerceAtMost(1f)
        }
        beltScrollPx += dtSec * (if (phaseT < 0.42f) 32f else 255f) * speedMultiplier
        phaseT = (phaseT + dtSec * speedMultiplier / 0.48f).coerceAtMost(1f)
        if (phaseT >= 1f) {
            advanceMainItemWithOutgoing(
                items = items,
                completedKeys = completedKeys,
                failedKeys = failedKeys,
                sealed = true,
                corrupted = currentItemCorrupted
            )
        }
    }

    /**
     * 计算顶部 4×4 图标网格中第 [cellIdx] 个像素格在舞台中的归一化坐标。
     *
     * @param cellIdx 4×4 图标格索引（`0..15`）。
     * @return 对应图标格中心在舞台中的归一化偏移坐标。
     */
    private fun iconCellNormPosition(cellIdx: Int): Offset {
        val col = cellIdx % 4
        val row = cellIdx / 4
        val gridCenterX = if (hasFastLaneItems && direction == ChoreographyDirection.BACKUP) 0.24f else 0.46f
        val gridCenterY = 0.23f
        val cellStepX = 0.034f
        val cellStepY = 0.046f
        return Offset(
            x = gridCenterX + (col - 1.5f) * cellStepX,
            y = gridCenterY + (row - 1.5f) * cellStepY
        )
    }

    /**
     * 将真实 4×4 图标 ARGB 列表转为 16 色 Compose [Color] 列表；缺失时回退至应用高亮色板。
     *
     * @param grid 16 格 ARGB 整数数组。
     * @param accents 备用高亮色板。
     * @return 长度为 16 的不透明 [Color] 列表。
     */
    private fun resolveIconGridColors(grid: List<Int>, accents: List<Int>): List<Color> {
        if (grid.size >= 16) {
            return List(16) { idx ->
                Color(grid[idx]).copy(alpha = 1f)
            }
        }
        val fallback = if (accents.isNotEmpty()) {
            accents.map { Color(it).copy(alpha = 1f) }
        } else {
            AcrylicVoxelCubeState.DEFAULT_PALETTE
        }
        return List(16) { idx -> fallback[idx % fallback.size] }
    }

    companion object {
        /** 并行快车道最大同屏通道数（与后台 3 路小应用线程池一一对应）。 */
        const val FAST_LANE_CAPACITY: Int = 3

        /** 多张隐私模糊缩略图在切片/重建阶段的自动轮换间隔（秒）。 */
        const val VISUAL_FRAME_ROTATE_INTERVAL_SEC: Float = 0.42f

        /** 主线动态追赶倍速上限（解除旧版 2.6x 硬上限以支持高吞吐平滑追赶）。 */
        const val MAX_MAIN_SPEED_MULTIPLIER: Float = 8.0f

        /** 快车道动态追赶倍速上限（用于 20–60+ 小 APK/s 场景流畅推进）。 */
        const val MAX_FAST_SPEED_MULTIPLIER: Float = 10.0f

        /** 单次快车道迷你箱最多合并消费的同状态已终态小应用数。 */
        const val MAX_FAST_COALESCE_BATCH: Int = 8

        /** 快车道项状态：待派发。 */
        private const val FAST_STATE_PENDING: Byte = 0

        /** 快车道项状态：已在途槽位中演示。 */
        private const val FAST_STATE_ACTIVE: Byte = 1

        /** 快车道项状态：已完成或已合并消费。 */
        private const val FAST_STATE_DONE: Byte = 2
    }
}
