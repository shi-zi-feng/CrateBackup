package io.cratebackup.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.cratebackup.app.data.ArchiveCatalogStore
import io.cratebackup.app.data.BackupPipelineRepository
import io.cratebackup.app.data.InstalledAppScanner
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.data.SafMirrorHelper
import io.cratebackup.app.data.SettingsRepository
import io.cratebackup.app.domain.ActiveBackupState
import io.cratebackup.app.domain.AppCategory
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupStage
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.domain.RestoreStage
import io.cratebackup.app.domain.RestoreUiState
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.nativebridge.DefaultRustNativeEngine
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * CrateBackup 主界面视图模型。
 *
 * 统一管理引导页（OOBE）、多用户/系统应用扫描、分类筛选、基于 `appKey`（`"$userId:$packageName"`）的独立选择与批量备份流水线、
 * 协作式取消、BLAKE3 校验、Root/非 Root 还原以及 DataStore 配置持久化。
 *
 * @property application Android 应用实例，用于访问上下文、包管理器与存储目录。
 */
class CrateBackupViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepository = SettingsRepository(application)
    private val rootShellHelper = RootShellHelper()
    private val appScanner = InstalledAppScanner(application, rootShellHelper)
    private val nativeEngine = DefaultRustNativeEngine()
    private val catalogStore = ArchiveCatalogStore(
        File(application.filesDir, "cratebackup_catalog.json")
    )
    private val safMirrorHelper = SafMirrorHelper(application)
    private val pipelineRepository = BackupPipelineRepository(
        workCacheDir = File(application.cacheDir, "cratebackup_work"),
        nativeEngine = nativeEngine,
        rootShellHelper = rootShellHelper,
        catalogStore = catalogStore,
        safMirrorHelper = safMirrorHelper,
        apkInstallerLauncher = BackupPipelineRepository.createSystemApkInstaller(application)
    )

    private val _uiState = MutableStateFlow(
        CrateBackupUiState(
            rustEngineVersion = nativeEngine.engineVersion()
        )
    )

    /**
     * 对外暴露的只读界面状态流。
     */
    val uiState: StateFlow<CrateBackupUiState> = _uiState.asStateFlow()

    private var backupJob: Job? = null
    private var currentCancelFlagFile: File? = null
    private var lastIncludeSystemApps: Boolean? = null

    init {
        observeSettings()
        checkRootStatus()
        refreshArchives()
    }

    /**
     * 订阅 DataStore 配置变更，并在系统应用过滤条件变化时自动重新扫描应用列表。
     */
    private fun observeSettings() {
        viewModelScope.launch {
            settingsRepository.settingsFlow
                .distinctUntilChanged()
                .collect { settings ->
                    val shouldRefreshApps = lastIncludeSystemApps == null ||
                        lastIncludeSystemApps != settings.includeSystemApps
                    lastIncludeSystemApps = settings.includeSystemApps

                    _uiState.update { state ->
                        state.copy(settings = settings)
                    }
                    if (shouldRefreshApps) {
                        refreshApps()
                    }
                }
        }
    }

    /**
     * 完成首次启动引导（OOBE），保存模式与可选备份目录并进入主工坊。
     *
     * @param mode 用户选择的备份模式（Root 或无 Root）。
     * @param customDirPath 可选自定义本地路径。
     * @param treeUri 可选 SAF 目录树 URI 字符串。
     */
    fun completeOobe(mode: BackupMode, customDirPath: String?, treeUri: String?) {
        viewModelScope.launch {
            settingsRepository.completeOobe(mode, customDirPath, treeUri)
            val modeLabel = if (mode == BackupMode.ROOT) "Root 全量模式" else "无 Root 轻享模式"
            _uiState.update { it.copy(toastMessage = "已进入 CrateBackup 工坊 · $modeLabel") }
        }
    }

    /**
     * 异步检测当前设备是否具备可用的 Root（`su`）权限；若权限状态发生变化则自动刷新多用户分身列表。
     */
    fun checkRootStatus() {
        viewModelScope.launch {
            val previous = _uiState.value.rootAvailable
            val available = rootShellHelper.isRootAvailable()
            _uiState.update { it.copy(rootAvailable = available) }
            if (available != previous) {
                refreshApps()
            }
        }
    }

    /**
     * 在后台重新扫描已安装应用（含多用户分身与按需包含的系统应用）并提取图标亚克力主色板。
     */
    fun refreshApps() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingApps = true) }
            val snapshot = _uiState.value
            val includeSystem = snapshot.settings.includeSystemApps ||
                snapshot.selectedCategory == AppCategory.SYSTEM
            val rootReady = snapshot.rootAvailable

            val scanResult = runCatching {
                appScanner.scanInstalledApps(
                    includeSystemApps = includeSystem,
                    rootAvailable = rootReady
                )
            }.getOrNull()

            if (scanResult != null) {
                _uiState.update { state ->
                    val validKeys = scanResult.apps.mapTo(HashSet()) { it.appKey }
                    state.copy(
                        apps = scanResult.apps,
                        availableUsers = scanResult.availableUsers,
                        isLoadingApps = false,
                        selectedPackages = state.selectedPackages.intersect(validKeys)
                    )
                }
            } else {
                _uiState.update { it.copy(isLoadingApps = false) }
            }
        }
    }

    /**
     * 重新从本地索引加载纸箱仓库中的全部历史归档记录。
     */
    fun refreshArchives() {
        viewModelScope.launch {
            val records = catalogStore.loadRecords(pruneMissing = true)
            _uiState.update { it.copy(archives = records) }
        }
    }

    /**
     * 更新应用列表搜索过滤关键词。
     *
     * @param query 用户输入的搜索词。
     */
    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    /**
     * 切换工坊顶部的应用分类过滤器；当切换至 [AppCategory.SYSTEM] 且当前尚未扫描系统应用时自动触发扫描。
     *
     * @param category 目标分类枚举。
     */
    fun updateCategoryFilter(category: AppCategory) {
        val prev = _uiState.value.selectedCategory
        _uiState.update { it.copy(selectedCategory = category) }
        if (category == AppCategory.SYSTEM &&
            prev != AppCategory.SYSTEM &&
            _uiState.value.apps.none { it.isSystemApp }
        ) {
            refreshApps()
        }
    }

    /**
     * 切换单个应用实例的选中状态（按 `appKey = "$userId:$packageName"` 唯一标识）；备份进行中时禁止修改勾选集合。
     *
     * @param appKey 目标应用实例的唯一键（格式 `"$userId:$packageName"`）。
     */
    fun toggleAppSelection(appKey: String) {
        if (_uiState.value.activeBackup.isRunning) return
        _uiState.update { state ->
            val updated = state.selectedPackages.toMutableSet()
            if (!updated.add(appKey)) {
                updated.remove(appKey)
            }
            state.copy(selectedPackages = updated)
        }
    }

    /**
     * 全选当前匹配 [CrateBackupUiState.selectedCategory] 与 [CrateBackupUiState.searchQuery] 的所有可见应用实例。
     */
    fun selectAllVisible() {
        if (_uiState.value.activeBackup.isRunning) return
        _uiState.update { state ->
            val visibleKeys = filterApps(
                apps = state.apps,
                category = state.selectedCategory,
                query = state.searchQuery
            ).map { it.appKey }
            state.copy(selectedPackages = state.selectedPackages + visibleKeys)
        }
    }

    /**
     * 清空当前所有已勾选的应用实例。
     */
    fun clearSelection() {
        if (_uiState.value.activeBackup.isRunning) return
        _uiState.update { it.copy(selectedPackages = emptySet()) }
    }

    /**
     * 启动对当前已勾选应用实例的批量打包备份任务。
     *
     * 主空间（User 0）与分身空间（如 User 999）的应用按各自 `appKey` 独立打包；
     * 若开启加密但未提供口令则提示用户并拒绝启动。
     *
     * @param passphraseOverride 可选本次临时覆盖口令（为空时回落至设置中的默认口令；严禁记录到日志）。
     */
    fun startBackup(passphraseOverride: String? = null) {
        val snapshot = _uiState.value
        if (snapshot.activeBackup.isRunning) return

        val selectedApps = snapshot.apps.filter { it.appKey in snapshot.selectedPackages }
        if (selectedApps.isEmpty()) {
            _uiState.update { it.copy(toastMessage = "请先选择至少一个应用再开始打包") }
            return
        }

        val settings = snapshot.settings
        val effectivePassphrase = passphraseOverride?.takeIf { it.isNotEmpty() }
            ?: settings.defaultPassphrase.takeIf { it.isNotEmpty() }

        if (settings.encryptionEnabled && effectivePassphrase.isNullOrEmpty()) {
            _uiState.update { it.copy(toastMessage = "已开启加密备份，请先输入加密口令") }
            return
        }

        if (settings.mode == BackupMode.ROOT && !snapshot.rootAvailable) {
            _uiState.update { it.copy(toastMessage = "当前未检测到 Root 权限，请在设置中切换为无 Root 模式或授予 su 权限") }
            return
        }

        val cancelDir = File(getApplication<Application>().cacheDir, "cratebackup_cancel").apply {
            if (!exists()) mkdirs()
        }
        val cancelFlag = File(cancelDir, "cancel_${System.currentTimeMillis()}.flag")
        currentCancelFlagFile = cancelFlag

        backupJob = viewModelScope.launch {
            val completed = LinkedHashSet<String>()
            val failed = LinkedHashMap<String, String>()
            var cancelled = false

            try {
                for ((idx, app) in selectedApps.withIndex()) {
                    if (cancelFlag.exists()) {
                        cancelled = true
                        break
                    }

                    val outcome = pipelineRepository.backupSingleApp(
                        app = app,
                        index = idx + 1,
                        totalApps = selectedApps.size,
                        settings = settings,
                        effectivePassphrase = effectivePassphrase,
                        cancelFlagFile = cancelFlag,
                        completedPackages = completed.toSet(),
                        failedPackages = failed.toMap(),
                        onStateUpdate = { activeState ->
                            _uiState.update { it.copy(activeBackup = activeState) }
                        }
                    )

                    if (outcome.cancelled) {
                        cancelled = true
                        break
                    } else if (outcome.record != null) {
                        completed.add(app.appKey)
                        val updatedArchives = catalogStore.loadRecords(pruneMissing = true)
                        _uiState.update { it.copy(archives = updatedArchives) }
                    } else {
                        failed[app.appKey] = outcome.error ?: "未知错误"
                    }
                }

                val finalStage = when {
                    cancelled -> BackupStage.CANCELLED
                    completed.isEmpty() && failed.isNotEmpty() -> BackupStage.FAILED
                    else -> BackupStage.COMPLETED
                }
                val summaryMessage = when (finalStage) {
                    BackupStage.CANCELLED -> "已取消打包（已完成 ${completed.size}/${selectedApps.size}）"
                    BackupStage.FAILED -> "打包失败（${failed.values.firstOrNull() ?: "请检查存储与权限"}）"
                    else -> if (failed.isEmpty()) {
                        "全部 ${completed.size} 个应用已封箱归档完成"
                    } else {
                        "完成 ${completed.size} 个，失败 ${failed.size} 个"
                    }
                }

                _uiState.update { state ->
                    state.copy(
                        activeBackup = ActiveBackupState(
                            isRunning = false,
                            currentApp = null,
                            currentIndex = selectedApps.size,
                            totalApps = selectedApps.size,
                            stage = finalStage,
                            chunkIndex = if (finalStage == BackupStage.COMPLETED) 64 else state.activeBackup.chunkIndex,
                            totalChunks = 64,
                            progressFraction = if (finalStage == BackupStage.COMPLETED) 1f else state.activeBackup.progressFraction,
                            statusMessage = summaryMessage,
                            completedPackages = completed.toSet(),
                            failedPackages = failed.toMap()
                        ),
                        toastMessage = summaryMessage
                    )
                }
            } finally {
                withContext(Dispatchers.IO) {
                    cancelFlag.delete()
                }
                currentCancelFlagFile = null
            }
        }
    }

    /**
     * 触发当前批量备份任务的协作式取消：写入取消标志文件以中止 Rust 底层打包循环并清理临时文件。
     */
    fun cancelBackup() {
        val flagFile = currentCancelFlagFile ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                flagFile.parentFile?.mkdirs()
                flagFile.writeText("cancel", Charsets.UTF_8)
            }
        }
        _uiState.update { state ->
            state.copy(
                activeBackup = state.activeBackup.copy(
                    statusMessage = "正在安全取消并清理临时文件..."
                )
            )
        }
    }

    /**
     * 对纸箱仓库中的单条归档执行 BLAKE3 完整性校验（含可选加密校验）。
     *
     * @param archive 待校验的归档记录。
     * @param passphrase 可选解密口令（严禁输出到日志）。
     */
    fun verifyArchive(archive: ArchiveRecord, passphrase: String? = null) {
        viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    archives = state.archives.map {
                        if (it.id == archive.id) it.copy(verifiedState = VerifyState.VERIFYING) else it
                    }
                )
            }

            val effectivePassphrase = passphrase?.takeIf { it.isNotEmpty() }
                ?: _uiState.value.settings.defaultPassphrase.takeIf { it.isNotEmpty() }

            val outcome = pipelineRepository.verifyArchive(archive, effectivePassphrase)
            val refreshed = catalogStore.loadRecords(pruneMissing = true)
            _uiState.update { state ->
                state.copy(
                    archives = refreshed,
                    toastMessage = outcome.message
                )
            }
        }
    }

    /**
     * 还原指定的历史归档（依据当前备份模式执行 Root 全量含登录态还原或非 Root 系统安装器还原）。
     *
     * @param archive 待还原的归档记录。
     * @param passphrase 可选解密口令（严禁输出到日志）。
     */
    fun restoreArchive(archive: ArchiveRecord, passphrase: String? = null) {
        if (_uiState.value.restoreState.stage == RestoreStage.RESTORING) return

        val effectivePassphrase = passphrase?.takeIf { it.isNotEmpty() }
            ?: _uiState.value.settings.defaultPassphrase.takeIf { it.isNotEmpty() }

        if (archive.encrypted && effectivePassphrase.isNullOrEmpty()) {
            _uiState.update { it.copy(toastMessage = "该归档已加密，请输入解密口令后再还原") }
            return
        }

        val activeMode = _uiState.value.settings.mode
        if (activeMode == BackupMode.ROOT && !_uiState.value.rootAvailable) {
            _uiState.update { it.copy(toastMessage = "当前未检测到 Root 权限，无法执行 Root 还原") }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    restoreState = RestoreUiState(
                        stage = RestoreStage.RESTORING,
                        targetArchiveId = archive.id,
                        progressFraction = 0.02f,
                        message = "正在准备还原 ${archive.appName} (${archive.userLabel})..."
                    )
                )
            }

            val outcome = pipelineRepository.restoreArchive(
                archive = archive,
                activeMode = activeMode,
                passphrase = effectivePassphrase,
                onProgress = { progress, message ->
                    _uiState.update { state ->
                        state.copy(
                            restoreState = RestoreUiState(
                                stage = RestoreStage.RESTORING,
                                targetArchiveId = archive.id,
                                progressFraction = progress,
                                message = message
                            )
                        )
                    }
                }
            )

            _uiState.update { state ->
                state.copy(
                    restoreState = RestoreUiState(
                        stage = if (outcome.success) RestoreStage.SUCCESS else RestoreStage.FAILED,
                        targetArchiveId = archive.id,
                        progressFraction = if (outcome.success) 1f else state.restoreState.progressFraction,
                        message = outcome.message
                    ),
                    toastMessage = outcome.message
                )
            }
        }
    }

    /**
     * 删除指定归档的本地文件并从仓库索引移除。
     *
     * @param archive 待删除的归档记录。
     */
    fun deleteArchive(archive: ArchiveRecord) {
        viewModelScope.launch {
            val updated = pipelineRepository.deleteArchive(archive)
            _uiState.update {
                it.copy(
                    archives = updated,
                    toastMessage = "已删除归档：${archive.appName}"
                )
            }
        }
    }

    /**
     * 切换当前备份模式（Root / 无 Root）。
     *
     * @param mode 目标模式。
     */
    fun updateBackupMode(mode: BackupMode) {
        viewModelScope.launch {
            settingsRepository.updateBackupMode(mode)
            val label = if (mode == BackupMode.ROOT) "Root 全量模式" else "无 Root 轻享模式"
            _uiState.update { it.copy(toastMessage = "已切换为 $label") }
        }
    }

    /**
     * 更新 Zstandard 压缩等级档位。
     *
     * @param level 目标压缩档位。
     */
    fun updateCompressionLevel(level: CompressionLevel) {
        viewModelScope.launch {
            settingsRepository.updateCompressionLevel(level)
        }
    }

    /**
     * 更新归档加密开关及默认加密口令。
     *
     * @param enabled 是否开启加密。
     * @param passphrase 默认口令（严禁记录日志）。
     */
    fun updateEncryption(enabled: Boolean, passphrase: String) {
        viewModelScope.launch {
            settingsRepository.updateEncryption(enabled, passphrase)
        }
    }

    /**
     * 更新是否扫描并显示系统应用。
     *
     * @param include `true` 表示包含系统应用。
     */
    fun updateIncludeSystemApps(include: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateIncludeSystemApps(include)
        }
    }

    /**
     * 更新归档输出目录及可选 SAF 镜像目录树 URI。
     *
     * @param dirPath 本地目录路径。
     * @param treeUri 可选 SAF 目录树 URI。
     */
    fun updateBackupDirectory(dirPath: String, treeUri: String?) {
        viewModelScope.launch {
            settingsRepository.updateBackupDirectory(dirPath, treeUri)
            _uiState.update { it.copy(toastMessage = "已更新备份输出目录") }
        }
    }

    /**
     * 清除已展示的一次性提示消息。
     */
    fun clearToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    /**
     * 在 ViewModel 销毁时确保触发未完成备份任务的取消标记并释放协程资源。
     */
    override fun onCleared() {
        currentCancelFlagFile?.let { flag ->
            runCatching { flag.writeText("cancel", Charsets.UTF_8) }
        }
        backupJob?.cancel()
        super.onCleared()
    }

    companion object {

        /**
         * 根据分类枚举与搜索关键词过滤应用列表（支持按应用名、包名或空间标签检索）。
         *
         * @param apps 全量已扫描应用列表。
         * @param category 当前选中的应用分类。
         * @param query 搜索关键词。
         * @return 符合筛选条件的可见应用列表。
         */
        fun filterApps(
            apps: List<AppItem>,
            category: AppCategory,
            query: String
        ): List<AppItem> {
            val trimmed = query.trim()
            return apps.filter { app ->
                val matchesCategory = when (category) {
                    AppCategory.ALL -> true
                    AppCategory.USER -> !app.isSystemApp && !app.isClonedApp
                    AppCategory.CLONED -> app.isClonedApp
                    AppCategory.SYSTEM -> app.isSystemApp
                }
                val matchesQuery = trimmed.isEmpty() ||
                    app.appName.contains(trimmed, ignoreCase = true) ||
                    app.packageName.contains(trimmed, ignoreCase = true) ||
                    app.userLabel.contains(trimmed, ignoreCase = true)
                matchesCategory && matchesQuery
            }
        }
    }
}
