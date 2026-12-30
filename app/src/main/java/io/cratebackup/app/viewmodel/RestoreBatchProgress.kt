package io.cratebackup.app.viewmodel

import io.cratebackup.app.data.RestoreOutcome
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.ExtendedVisualFrame
import io.cratebackup.app.domain.RestoreStage
import io.cratebackup.app.domain.RestoreUiState
import io.cratebackup.app.extended.ExtendedAnimationVisualProvider

/**
 * 将 IO 协程和原生回调的乱序进度合并为一个批次快照。锁内只做内存更新，完成和失败均立即发布。
 * @param queue 本次固定的非空归档队列，已按 ID 去重。
 * @param emit 在持锁线程同步发布不可变快照，不能执行阻塞操作。
 */
internal class RestoreBatchProgress(
    private val queue: List<ArchiveRecord>,
    private val emit: (RestoreUiState) -> Unit
) {
    /** 仅包含正在执行的任务，按领取顺序选取主显示项。 */
    private val active = linkedMapOf<String, ArchiveRecord>()
    /** 单项的单调阶段进度，只有真正提交后才允许完成。 */
    private val fractions = linkedMapOf<String, Float>()
    /** 扩展数据恢复的结果明细，终态保留文件及短信的合并提示。 */
    private val details = mutableListOf<String>()
    /** 只累计已处理的任务权重，未知长度也占一个单位。 */
    private var finishedWeight = 0.0
    /** 总进度按归档大小估算，不把解包阶段的比例算作已成功写回的数据。 */
    private val totalWeight = queue.sumOf { it.archiveSizeBytes.coerceAtLeast(1L).toDouble() }
    /** 单调时钟只用于合并高频回调，不模拟磁盘进度。 */
    private var lastFrame = 0L
    /** 在工作线程之间构造快照，发布后集合不再修改。 */
    private var state = RestoreUiState(
        stage = RestoreStage.RESTORING,
        isRunning = true,
        batchArchives = queue,
        totalCount = queue.size,
        totalBytes = queue.sumOf { it.archiveSizeBytes.coerceAtLeast(0L) },
        message = "正在准备恢复，共 ${queue.size} 项",
        extendedVisualFrames = queue.mapNotNull { record ->
            val type = record.extendedDataType ?: return@mapNotNull null
            val spec = ExtendedAnimationVisualProvider.visualSpec(type)
            record.id to listOf(
                ExtendedVisualFrame(
                    pixelGrid = record.iconPixelGrid.takeIf { it.size == 16 } ?: spec.defaultPixelGrid,
                    blurredBitmap = null,
                    isVideo = spec.isVideo,
                    sourceLabel = spec.badgeLabel
                )
            )
        }.toMap()
    )

    /** 在主线程同步置位运行态，避免开始协程调度前重复点击。 */
    fun start() = emit(state)

    /**
     * 仅在扩展归档仍在解包时接受预览帧，结束后不再接收迟到回调。
     * @param id 归档标识。
     * @param frames 已在锁外采样的模糊缩略图。
     */
    @Synchronized
    fun preview(id: String, frames: List<ExtendedVisualFrame>) {
        if (id !in active || state.isCancelling) return
        state = state.copy(extendedVisualFrames = state.extendedVisualFrames + (id to frames))
        emit(state)
    }

    /**
     * 汇总原生校验、解包、安装和切换进度，约每秒最多二十次中间刷新。
     * @param record 当前归档。
     * @param fraction 归档处理比例，非有限值忽略。
     * @param message 脱敏的阶段描述。
     */
    @Synchronized
    fun update(record: ArchiveRecord, fraction: Float, message: String) {
        val id = record.id
        if (!state.isRunning || id in state.completedIds || id in state.failedIds ||
            id in state.awaitingInstallerIds || !fraction.isFinite()
        ) return
        val first = active.put(id, record) == null
        fractions[id] = maxOf(fractions[id] ?: 0f, fraction.coerceIn(0f, 0.999f))
        val now = System.nanoTime()
        if (!first && now - lastFrame < 50_000_000L) return
        lastFrame = now
        publish(if (active.size == 1) message else null)
    }

    /**
     * 接收单项结果，把系统安装器移交记录为待确认，未确认安装不会计为成功。
     * @param record 已退出恢复管线的归档。
     * @param outcome 事务收尾后的实际结果。
     */
    @Synchronized
    fun complete(record: ArchiveRecord, outcome: RestoreOutcome) {
        if (active.remove(record.id) == null) return
        fractions.remove(record.id)
        if (outcome.awaitingInstaller) {
            state = state.copy(
                awaitingInstallerIds = state.awaitingInstallerIds + (record.id to outcome.message)
            )
        } else if (outcome.success) {
            if (queue.size == 1 || record.extendedDataType == ExtendedDataType.FILES ||
                record.extendedDataType == ExtendedDataType.SMS
            ) details.add(outcome.message)
            state = state.copy(
                completedIds = state.completedIds + record.id,
                warningIds = outcome.warningMessage?.takeIf { it.isNotBlank() }?.let { warning ->
                    state.warningIds + (record.id to warning)
                } ?: state.warningIds,
                bytesRestored = state.bytesRestored + record.archiveSizeBytes.coerceAtLeast(0L)
            )
        } else if (!state.isCancelling || !outcome.message.startsWith("已取消")) {
            state = state.copy(failedIds = state.failedIds + (record.id to outcome.message))
        }
        finishedWeight += record.archiveSizeBytes.coerceAtLeast(1L)
        publish()
    }

    /** 主线程请求停止领取，等待安装、目录切换或回滚安全退出后才发布终态。 */
    @Synchronized
    fun cancelling() {
        if (!state.isRunning) return
        state = state.copy(isCancelling = true)
        publish()
    }

    /**
     * 在同一把锁内合并已结束项和全部在途项，避免后到的旧回调覆盖新完成数。
     * @param phase 单任务的阶段文案，多项并发时显示整体数量。
     */
    private fun publish(phase: String? = null) {
        val current = active.values.firstOrNull()
        val count = state.completedIds.size + state.failedIds.size + state.awaitingInstallerIds.size
        val weight = active.values.sumOf { it.archiveSizeBytes.coerceAtLeast(1L) * fractions.getValue(it.id).toDouble() }
        val ratio = ((finishedWeight + weight) / totalWeight).toFloat().coerceIn(0f, 0.9999f)
        state = state.copy(
            currentArchive = current,
            targetArchiveId = current?.id,
            currentIndex = (count + active.size).coerceAtMost(queue.size),
            activeFractions = fractions.toMap(),
            progressFraction = maxOf(state.progressFraction, ratio),
            message = when {
                state.isCancelling -> "正在取消，等待在途恢复安全结束…"
                phase != null -> phase
                else -> "已处理 $count/${queue.size} · 正在恢复 ${active.size} 项"
            }
        )
        emit(state)
    }

    /**
     * 所有工作协程退出后释放预览帧并收敛终态，缺失结果和部分失败不会显示全部成功。
     * @param error 批次级异常的脱敏说明，正常结束为 null。
     * @return 可直接展示的最终状态。
     */
    @Synchronized
    fun finish(error: String?): RestoreUiState {
        val success = state.completedIds.size
        val failures = state.failedIds.size
        val awaitingInstaller = state.awaitingInstallerIds.size
        val warnings = state.warningIds.size
        val handled = success + failures + awaitingInstaller
        val allDone = handled == queue.size
        val summary = when {
            error != null -> error
            state.isCancelling && !allDone -> "已取消恢复，成功 $success 项，失败 $failures 项"
            !allDone -> "恢复中断，已处理 $handled/${queue.size} 项"
            awaitingInstaller > 0 && failures > 0 ->
                "已恢复 $success 项，$awaitingInstaller 项等待系统安装确认，失败 $failures 项"
            awaitingInstaller > 0 -> "已恢复 $success 项，$awaitingInstaller 项等待系统安装确认"
            warnings > 0 && failures > 0 -> "已完成 $success 项，$warnings 项有附属内容未恢复，失败 $failures 项"
            warnings > 0 && queue.size == 1 -> details.firstOrNull() ?: "恢复步骤已完成，附属内容未完全恢复"
            warnings > 0 -> "恢复步骤已完成，$warnings 项有附属内容未恢复"
            queue.size == 1 -> state.failedIds.values.firstOrNull() ?: details.firstOrNull() ?: "已恢复"
            success == 0 -> "批量恢复失败，${state.failedIds.values.firstOrNull().orEmpty()}"
            failures > 0 -> "已恢复 $success 项，失败 $failures 项"
            else -> "全部 $success 项归档已恢复"
        }
        val message = if (queue.size > 1 && details.isNotEmpty()) {
            summary + " · " + details.joinToString("；")
        } else summary
        state = state.copy(
            stage = when {
                error != null -> RestoreStage.FAILED
                !allDone -> RestoreStage.FAILED
                awaitingInstaller > 0 && failures == 0 -> RestoreStage.WAITING_FOR_INSTALLER
                awaitingInstaller == 0 && failures == 0 && success == queue.size && warnings > 0 -> RestoreStage.PARTIAL
                awaitingInstaller == 0 && failures == 0 && success == queue.size -> RestoreStage.SUCCESS
                else -> RestoreStage.FAILED
            },
            isRunning = false,
            isEngineFinished = true,
            isCancelling = false,
            currentIndex = handled,
            targetArchiveId = null,
            currentArchive = null,
            progressFraction = if (allDone) 1f else state.progressFraction,
            message = message,
            activeFractions = emptyMap(),
            extendedVisualFrames = emptyMap()
        )
        return state
    }
}
