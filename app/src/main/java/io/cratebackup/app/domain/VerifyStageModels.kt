package io.cratebackup.app.domain

/**
 * 归档完整性校验（BLAKE3 X 光质检）流水线阶段枚举。
 *
 * 用于驱动 [VerifyUiState] 与完整性校验动画舞台的顶部状态文案、按钮切换及终态收敛。
 */
enum class VerifyStage {
    /** 空闲待机：尚未启动校验批次。 */
    IDLE,

    /** 质检中：后台正在流式计算并比对归档 BLAKE3 摘要。 */
    SCANNING,

    /** 已完成：本批次全部归档均已完成完整性校验。 */
    COMPLETED,

    /** 已取消：用户中途主动取消了剩余归档校验。 */
    CANCELLED
}

/**
 * 本轮校验未通过的原因，仅用于即时展示，不改变历史校验状态的序列化。
 * @property label 校验工位与归档卡片使用的短提示。
 */
enum class VerifyIssue(val label: String) {
    /** 摘要不符或归档格式存在明确异常。 */
    DAMAGED("内容损坏"),
    /** 无法完成认证，归档仍可在使用正确口令后重新校验。 */
    AUTHENTICATION("认证失败"),
    /** 当前无法访问文件、去重块或索引。 */
    UNREADABLE("读取失败")
}

/**
 * 纸箱仓库批量完整性校验任务的界面状态快照。
 *
 * 独立存放于 `VerifyStageModels.kt`，与 [RestoreUiState] 保持结构对称，
 * 用于驱动前端 `VerifyProgressStageScreen` 的顶部待检队列轮播、中央 X 光质检舞台
 * 以及实时通过/损坏统计胶囊。
 *
 * @property stage 当前完整性校验阶段。
 * @property isRunning 后台校验引擎是否仍在运行。
 * @property targetArchives 本批次待校验的目标归档记录列表。
 * @property currentArchive 后台当前正在执行 BLAKE3 校验的归档记录。
 * @property currentIndex 当前已处理到的归档序号（1-based，空闲时为 0）。
 * @property totalCount 本批次待校验的归档总数。
 * @property progressFraction 当前归档或总体校验进度比例（`0.0f..1.0f`）。
 * @property message 面向用户的实时质检状态提示文案。
 * @property passedIds 本批次校验通过的归档 ID 集合。
 * @property corruptedIds 本批次检测到损坏或校验失败的归档 ID 到失败原因的映射。
 * @property bytesVerified 本批次累计已完成校验的归档字节数。
 * @property totalBytes 本批次全部待校验归档的总字节数。
 * @property isEngineFinished 后台校验引擎是否已全部结束（用于控制「跳过动画」按钮显示）。
 * @property activeFractions 以归档标识为键的各路校验进度，仅保留运行中的项目。
 * @property speedBytesPerSec 各校验器每秒处理的字节总数，去重快照按逻辑字节统计。
 * @property issues 按归档标识区分内容损坏、认证失败和读取失败。
 * @property persistWarning 批量校验结果写回归档索引失败时的如实提示；写入正常时为 `null`。
 */
data class VerifyUiState(
    val stage: VerifyStage = VerifyStage.IDLE,
    val isRunning: Boolean = false,
    val targetArchives: List<ArchiveRecord> = emptyList(),
    val currentArchive: ArchiveRecord? = null,
    val currentIndex: Int = 0,
    val totalCount: Int = 0,
    val progressFraction: Float = 0f,
    val message: String = "",
    val passedIds: Set<String> = emptySet(),
    val corruptedIds: Map<String, String> = emptyMap(),
    val bytesVerified: Long = 0L,
    val totalBytes: Long = 0L,
    val isEngineFinished: Boolean = false,
    val activeFractions: Map<String, Float> = emptyMap(),
    val speedBytesPerSec: Long = 0L,
    val issues: Map<String, VerifyIssue> = emptyMap(),
    val persistWarning: String? = null
) {
    /**
     * 后台已完成终态判定（通过 + 损坏）的归档总数。
     */
    val finishedCount: Int
        get() = passedIds.size + corruptedIds.size
}
