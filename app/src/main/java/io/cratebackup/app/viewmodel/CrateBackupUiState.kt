package io.cratebackup.app.viewmodel

import io.cratebackup.app.domain.ActiveBackupState
import io.cratebackup.app.domain.AppCategory
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.RestoreUiState

/**
 * CrateBackup 全局界面状态快照（单一数据源）。
 *
 * 由 [CrateBackupViewModel] 统一维护并通过 `StateFlow` 暴露给所有 Compose 页面消费。
 *
 * @property settings 当前持久化的全局备份设置（含 OOBE 完成状态、模式、压缩等级与加密配置）。
 * @property rootAvailable 当前设备是否检测到可用 Root（`su`）权限。
 * @property apps 设备上扫描到的可备份应用列表（含主空间用户应用、多用户分身应用及系统应用）。
 * @property isLoadingApps 是否正在扫描已安装应用与提取图标色板。
 * @property selectedPackages 用户当前在工坊中勾选待备份的应用唯一键（`app.appKey`，即 `"$userId:$packageName"`）集合。
 * @property searchQuery 应用搜索框当前的过滤关键词。
 * @property selectedCategory 当前工坊顶部选中的应用分类过滤器。
 * @property availableUsers 当前设备检测到的 Android 用户空间列表（`userId` 到中文空间标签的映射）。
 * @property activeBackup 正在执行的批量打包流水线状态与 2.5D 动画驱动数据。
 * @property archives 纸箱仓库中的所有归档记录（按创建时间倒序）。
 * @property restoreState 纸箱仓库当前的还原任务进度状态。
 * @property rustEngineVersion Rust 原生引擎版本号与算法描述。
 * @property toastMessage 一次性提示消息（展示后由 UI 调用 `clearToast()` 消费）。
 */
data class CrateBackupUiState(
    val settings: BackupSettings = BackupSettings(),
    val rootAvailable: Boolean = false,
    val apps: List<AppItem> = emptyList(),
    val isLoadingApps: Boolean = false,
    val selectedPackages: Set<String> = emptySet(),
    val searchQuery: String = "",
    val selectedCategory: AppCategory = AppCategory.ALL,
    val availableUsers: List<Pair<Int, String>> = listOf(0 to "主空间"),
    val activeBackup: ActiveBackupState = ActiveBackupState(),
    val archives: List<ArchiveRecord> = emptyList(),
    val restoreState: RestoreUiState = RestoreUiState(),
    val rustEngineVersion: String = "",
    val toastMessage: String? = null
)
