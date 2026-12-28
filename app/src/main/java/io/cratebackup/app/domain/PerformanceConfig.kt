package io.cratebackup.app.domain

/**
 * 控制应用备份、应用恢复与归档校验可领取的任务数，实际并发还受设备资源与互斥策略限制。
 *
 * @property label 设置页显示的中文名称。
 * @property limit 预设并发上限，自定义模式由用户分别指定。
 */
enum class PerformanceMode(val label: String, val limit: Int) {
    /** 单任务运行，降低存储争用。 */
    ECO("省电", 1),
    /** 默认同时处理最多四项。 */
    SMART("智能", 4),
    /** 高吞吐设备允许同时处理最多六项。 */
    FAST("极速", 6),
    /** 使用分别保存的备份、恢复和校验上限。 */
    CUSTOM("自定义", 8)
}

/**
 * 每个批次启动时读取一次，切换预设保留上次自定义值。
 *
 * @property mode 当前性能模式，旧安装默认智能。
 * @property customBackup 自定义模式的备份并发上限（`1..8`）。
 * @property customVerify 自定义模式的校验并发上限（`1..8`）。
 * @property customRestore 自定义模式的恢复并发上限（`1..8`）。
 */
data class PerformanceConfig(
    val mode: PerformanceMode = PerformanceMode.SMART,
    val customBackup: Int = 4,
    val customVerify: Int = 4,
    val customRestore: Int = 4
) {
    /** 前台、定时和小组件应用备份共用的并发上限，防御越界偏好值。 */
    val backupLimit: Int get() = if (mode == PerformanceMode.CUSTOM) customBackup.coerceIn(1, 8) else mode.limit

    /** 批量完整性校验的并发上限，单个归档始终完整读取。 */
    val verifyLimit: Int get() = if (mode == PerformanceMode.CUSTOM) customVerify.coerceIn(1, 8) else mode.limit

    /** 批量应用恢复的并发上限；自定义模式钳制在 `1..8`，其余预设与省电 1、智能 4、极速 6 一致。 */
    val restoreLimit: Int get() = if (mode == PerformanceMode.CUSTOM) customRestore.coerceIn(1, 8) else mode.limit
}
