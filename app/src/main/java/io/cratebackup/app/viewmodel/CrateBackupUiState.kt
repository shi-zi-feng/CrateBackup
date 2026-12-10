package io.cratebackup.app.viewmodel

import io.cratebackup.app.domain.ActiveBackupState
import io.cratebackup.app.domain.AppBackupScope
import io.cratebackup.app.domain.AppCategory
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.AppSortField
import io.cratebackup.app.domain.ArchiveBrowserUiState
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSession
import io.cratebackup.app.domain.BackupFailureRecord
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.BenchmarkUiState
import io.cratebackup.app.domain.CloudUiState
import io.cratebackup.app.domain.ExtendedBackupUiState
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.FtpUiState
import io.cratebackup.app.domain.LanTransferState
import io.cratebackup.app.domain.RestoreScope
import io.cratebackup.app.domain.RestoreUiState
import io.cratebackup.app.domain.SortDirection
import io.cratebackup.app.domain.VerifyUiState

/** 前台或后台归档完整性校验的实时进度与汇总结果状态。 */
data class VerificationUiState(
    val isRunning: Boolean = false,
    val dialogVisible: Boolean = false,
    val totalCount: Int = 0,
    val completedCount: Int = 0,
    val progressFraction: Float = 0f,
    val currentAppName: String = "",
    val statusMessage: String = "",
    val validCount: Int = 0,
    val invalidCount: Int = 0
)

/**
 * CrateBackup 全局界面状态快照（单一数据源）。
 *
 * 由 [CrateBackupViewModel] 统一维护并通过 `StateFlow` 暴露给所有 Compose 页面消费。
 *
 * @property settings 当前持久化的全局备份设置。
 * @property rootAvailable 当前设备是否检测到可用 Root（`su`）权限。
 * @property shizukuAvailable 当前设备是否检测到运行中的 Shizuku 服务。
 * @property shizukuGranted 当前应用是否已获得 Shizuku 授权。
 * @property batteryOptimizationIgnored 当前应用是否已加入系统电池优化白名单。
 * @property apps 设备上扫描到的可备份应用列表（含主空间用户应用、多用户分身应用及系统应用）。
 * @property isLoadingApps 是否正在扫描已安装应用列表。
 * @property selectedPackages 用户当前在工坊中勾选待备份的应用唯一键（`app.appKey`）集合。
 * @property selectedExtendedTypes 用户在主备份流程第二步勾选待一并打包的扩展数据类型集合（联系人/短信/通话记录/Wi-Fi/桌面布局）。
 * @property appBackupScopes 按应用 `appKey` 记录的细粒度备份内容配置（本体 / 数据开关覆盖映射）。
 * @property searchQuery 应用搜索框当前的过滤关键词。
 * @property selectedCategory 当前工坊顶部选中的应用分类过滤器。
 * @property sortField 当前应用列表的排序字段（默认按大小）。
 * @property sortDirection 当前应用列表的排序方向（默认降序）。
 * @property availableUsers 当前设备检测到的 Android 用户空间列表（`userId` 到中文空间标签的映射）。
 * @property activeBackup 正在执行的批量打包流水线状态与 2.5D 动画驱动数据。
 * @property activeBackupMainKey 双轨并发打包期间主线大应用轨道当前活跃项唯一键（与快车道严格分离，避免状态抖动）。
 * @property activeBackupFastTrackKeys 双轨并发打包期间快车道 3 路线程池中当前活跃的小应用唯一键集合。
 * @property extendedEstimatedSizes 本次打包前异步估算得到的扩展数据体积映射（字节，用于总计体积展示兜底）。
 * @property archives 纸箱仓库中的所有归档记录（按创建时间倒序）。
 * @property backupSessions 按备份批次聚合的历史备份会话列表（按最新时间倒序）。
 * @property activeRestoreSessionId 当前已点开准备批量还原的批次会话 ID。
 * @property activeRestoreScope 三步式专项恢复向导第 2 步选定的恢复范围（全部 / 仅应用 / 仅相册照片与视频 / 仅其他扩展数据）。
 * @property selectedRestoreIds 当前还原批次内已勾选待还原的归档 ID 集合（打开批次时默认全选，选择范围后按范围自动预选）。
 * @property restoreState 纸箱仓库单条或批量还原任务的实时进度状态。
 * @property verifyState 纸箱仓库 BLAKE3 完整性校验（2.5D X 光质检舞台）实时状态快照。
 * @property lanState 局域网自动发现与一键换机互传状态。
 * @property ftpState 远程 FTP 连接测试与上传/下载状态。
 * @property cloudState 云端 / NAS（WebDAV / SFTP / SMB）远程备份与断点续传状态。
 * @property archiveBrowserState 归档内部文件浏览器与单文件提取状态。
 * @property extendedBackupState 扩展个人与系统数据（联系人/短信/通话记录/Wi-Fi/桌面布局）备份状态。
 * @property benchmarkState 性能压测状态与结果（仅供内部诊断）。
 * @property rustEngineVersion 引擎版本号描述。
 * @property toastMessage 一次性提示消息（展示后由 UI 调用 `clearToast()` 消费）。
 */
data class CrateBackupUiState(
    val settings: BackupSettings = BackupSettings(),
    val rootAvailable: Boolean = false,
    val shizukuAvailable: Boolean = false,
    val shizukuGranted: Boolean = false,
    val batteryOptimizationIgnored: Boolean = false,
    val apps: List<AppItem> = emptyList(),
    val isLoadingApps: Boolean = false,
    val selectedPackages: Set<String> = emptySet(),
    val selectedExtendedTypes: Set<ExtendedDataType> = emptySet(),
    val appBackupScopes: Map<String, AppBackupScope> = emptyMap(),
    val searchQuery: String = "",
    val selectedCategory: AppCategory = AppCategory.ALL,
    val sortField: AppSortField = AppSortField.SIZE,
    val sortDirection: SortDirection = SortDirection.DESC,
    val availableUsers: List<Pair<Int, String>> = listOf(0 to "主空间"),
    val activeBackup: ActiveBackupState = ActiveBackupState(),
    val activeBackupMainKey: String? = null,
    val activeBackupFastTrackKeys: Set<String> = emptySet(),
    val extendedEstimatedSizes: Map<ExtendedDataType, Long> = emptyMap(),
    val verification: VerificationUiState = VerificationUiState(),
    val archives: List<ArchiveRecord> = emptyList(),
    val backupSessions: List<BackupSession> = emptyList(),
    val backupFailures: List<BackupFailureRecord> = emptyList(),
    val activeRestoreSessionId: String? = null,
    val activeRestoreScope: RestoreScope = RestoreScope.ALL,
    val selectedRestoreIds: Set<String> = emptySet(),
    val restoreState: RestoreUiState = RestoreUiState(),
    val verifyState: VerifyUiState = VerifyUiState(),
    val lanState: LanTransferState = LanTransferState(),
    val ftpState: FtpUiState = FtpUiState(),
    val cloudState: CloudUiState = CloudUiState(),
    val archiveBrowserState: ArchiveBrowserUiState = ArchiveBrowserUiState(),
    val extendedBackupState: ExtendedBackupUiState = ExtendedBackupUiState(),
    val benchmarkState: BenchmarkUiState = BenchmarkUiState(),
    val rustEngineVersion: String = "",
    val toastMessage: String? = null
) {

    /**
     * 获取指定应用实例当前生效的备份内容范围（若未单独设置，则默认开启本体，并在 Root/Shizuku 模式下默认开启数据）。
     *
     * @param appKey 应用多用户唯一键（`"$userId:$packageName"`）。
     * @return 该应用的 [AppBackupScope]。
     */
    fun scopeFor(appKey: String): AppBackupScope {
        return appBackupScopes[appKey] ?: AppBackupScope(
            includeApk = true,
            includeData = settings.mode == BackupMode.ROOT || settings.mode == BackupMode.SHIZUKU
        )
    }
}
