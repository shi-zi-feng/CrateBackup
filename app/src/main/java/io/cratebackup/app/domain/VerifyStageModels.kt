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
 * 本轮校验未通过的原因。只用于即时展示，不改变历史校验状态枚举的序列化。
 *
 * @property label 工位与卡片的短提示。
 */
enum class VerifyIssue(val label: String) {
    /** 摘要不符或格式明确异常。 */
    DAMAGED("内容损坏"),
    /** 无法完成认证，不能据此推断归档损坏。 */
    AUTHENTICATION("认证失败"),
    /** 暂时无法访问文件、去重块或索引。 */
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
 * @property dependencyWarningCount 本批次中存在增量父链断裂或父归档尚未校验的归档数量，用于区分单文件校验与依赖有效性。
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
    val persistWarning: String? = null,
    val dependencyWarningCount: Int = 0
) {
    /**
     * 后台已完成判定的总数，包含通过、明确损坏以及认证/读取未确认的归档。
     */
    val finishedCount: Int
        get() = passedIds.size + corruptedIds.size

    /**
     * 本批次明确判定为内容损坏（[VerifyIssue.DAMAGED]）的归档数量。
     */
    val damagedCount: Int
        get() = corruptedIds.keys.count { issues[it] == VerifyIssue.DAMAGED }

    /**
     * 本批次因口令认证未通过（[VerifyIssue.AUTHENTICATION]）而保留待校验状态的归档数量。
     */
    val authFailedCount: Int
        get() = corruptedIds.keys.count { issues[it] == VerifyIssue.AUTHENTICATION }

    /**
     * 本批次因暂时无法读取文件或分块（[VerifyIssue.UNREADABLE]）而保留待校验状态的归档数量。
     */
    val unreadableCount: Int
        get() = corruptedIds.keys.count { id ->
            val issue = issues[id]
            issue == VerifyIssue.UNREADABLE || issue == null
        }

    /**
     * 本批次未能确认完好且未明确损坏的归档总数（认证失败 + 读取失败），均对应 [VerifyState.UNKNOWN]。
     */
    val unconfirmedCount: Int
        get() = authFailedCount + unreadableCount

    /**
     * 本批次尚未执行或因取消而被跳过的归档数量。
     */
    val pendingOrSkippedCount: Int
        get() = (totalCount - finishedCount).coerceAtLeast(0)

    /**
     * 本批次是否存在明确判定为内容损坏的归档。
     */
    val hasDamaged: Boolean
        get() = damagedCount > 0

    /**
     * 本批次是否存在因认证或读取失败而未能确认的归档。
     */
    val hasUnconfirmed: Boolean
        get() = unconfirmedCount > 0

    /**
     * 本批次全部目标归档是否均已实际完成单文件校验并判定通过（不含空批次或被跳过项）。
     */
    val allFilesPassed: Boolean
        get() = totalCount > 0 && passedIds.size == totalCount && corruptedIds.isEmpty()
}
