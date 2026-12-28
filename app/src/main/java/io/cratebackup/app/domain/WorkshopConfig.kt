package io.cratebackup.app.domain

/**
 * 备份和校验舞台的绘制策略，不改变后台任务额度与归档格式。
 *
 * @property label 设置页展示名称。
 */
enum class WorkshopMode(val label: String) {
    /** 根据并行数量和系统负载减少绘制细节。 */
    SMART("智能"),
    /** 优先保留体素、纸箱表情与光效。 */
    FULL("完整"),
    /** 仅显示轻量纸箱和实际进度。 */
    SIMPLE("简洁"),
    /** 用静态任务列表替代工坊画布。 */
    OFF("关闭")
}

/**
 * 与性能设置独立持久化的工坊偏好。仅在界面层消费，不向后台调度器传递。
 *
 * @property mode 默认根据运行情况选择绘制细节。
 * @property stations 最大动画工位数，零表示自动，其余为一至八。
 * @property simplifyWhenHot 系统温控达到中等时切换为轻量绘制。
 * @property showPercent 是否在队列和工位展示每项的百分比。
 * @property quickDispatch 新任务等待工位时是否加速已完成纸箱的退场。
 */
data class WorkshopConfig(
    val mode: WorkshopMode = WorkshopMode.SMART,
    val stations: Int = 0,
    val simplifyWhenHot: Boolean = true,
    val showPercent: Boolean = true,
    val quickDispatch: Boolean = true
)
