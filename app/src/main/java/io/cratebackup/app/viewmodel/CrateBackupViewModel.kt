package io.cratebackup.app.viewmodel

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.cratebackup.app.data.ArchiveCatalogStore
import io.cratebackup.app.data.ArchiveImportSupport
import io.cratebackup.app.data.ArchiveTransferPlan
import io.cratebackup.app.data.ArchiveTransferPlanner
import io.cratebackup.app.data.BackupFailureStore
import io.cratebackup.app.data.BackupDirectoryAccess
import io.cratebackup.app.data.BackupPipelineRepository
import io.cratebackup.app.data.BackupSelectionStore
import io.cratebackup.app.data.DualTrackBackupScheduler
import io.cratebackup.app.data.BatchConcurrency
import io.cratebackup.app.data.ExtendedDataSourceStore
import io.cratebackup.app.data.InstalledAppScanner
import io.cratebackup.app.data.LanDiscoveryManager
import io.cratebackup.app.data.LanPinStore
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.data.TransferSpeedSmoother
import io.cratebackup.app.data.VerifyResultBatchPersister
import io.cratebackup.app.data.WifiDirectManager
import io.cratebackup.app.data.RootStoragePathResolver
import io.cratebackup.app.data.SafMirrorHelper
import io.cratebackup.app.data.SettingsRepository
import io.cratebackup.app.data.SystemAppStatsProvider
import io.cratebackup.app.domain.ActiveBackupState
import io.cratebackup.app.domain.AppBackupScope
import io.cratebackup.app.domain.AppCategory
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.AppSortField
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.ArchiveBrowserUiState
import io.cratebackup.app.domain.ArchiveDependencyInspector
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupFailureDetails
import io.cratebackup.app.domain.BackupFailureRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSession
import io.cratebackup.app.domain.BackupStage
import io.cratebackup.app.domain.BenchmarkUiState
import io.cratebackup.app.domain.CloudRemoteConfig
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.domain.PerformanceConfig
import io.cratebackup.app.domain.WorkshopConfig
import io.cratebackup.app.domain.WorkshopMode
import io.cratebackup.app.domain.VerifyIssue
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.ExtendedVisualFrame
import io.cratebackup.app.domain.FtpConfig
import io.cratebackup.app.domain.FtpUiState
import io.cratebackup.app.domain.KeepAliveConfig
import io.cratebackup.app.domain.LanPeer
import io.cratebackup.app.domain.LanTransferState
import io.cratebackup.app.domain.MediaKind
import io.cratebackup.app.domain.OobeModePermissionCheck
import io.cratebackup.app.domain.QrPairingPayload
import io.cratebackup.app.domain.RestoreScope
import io.cratebackup.app.domain.RestoreStage
import io.cratebackup.app.domain.RestoreUiState
import io.cratebackup.app.domain.ScheduleBackupConfig
import io.cratebackup.app.domain.SortDirection
import io.cratebackup.app.domain.VerifyStage
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.domain.VerifyUiState
import io.cratebackup.app.domain.checkRootPermission
import io.cratebackup.app.domain.filterByRestoreScope
import io.cratebackup.app.extended.ExtendedAnimationVisualProvider
import io.cratebackup.app.extended.ExtendedDataBackupService
import io.cratebackup.app.nativebridge.BackupProgressCallback
import io.cratebackup.app.nativebridge.DefaultRustNativeEngine
import io.cratebackup.app.service.BatteryOptimizationHelper
import io.cratebackup.app.service.KeepAliveForegroundService
import io.cratebackup.app.transfer.QrCodeHelper
import io.cratebackup.app.widget.CrateBackupWidgetProvider
import io.cratebackup.app.worker.ScheduleBackupManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * CrateBackup 主界面视图模型。
 *
 * 统一管理引导页（OOBE）、多用户/系统应用扫描、分类筛选、基于 `appKey`（`"$userId:$packageName"`）的独立选择与批量备份流水线、
 * 协作式取消、BLAKE3 校验、Root 还原以及 DataStore 配置持久化。
 *
 * @property application Android 应用实例，用于访问上下文、包管理器与存储目录。
 */
class CrateBackupViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepository = SettingsRepository(application)
    private val backupSelectionStore = BackupSelectionStore(application)
    private val initialBackupSelection = backupSelectionStore.load()
    private val rootShellHelper = RootShellHelper()
    private val scheduleBackupManager = ScheduleBackupManager(application)
    private val extendedDataBackupService = ExtendedDataBackupService(application, rootShellHelper)
    private val appScanner = InstalledAppScanner(application, rootShellHelper)
    private val nativeEngine = DefaultRustNativeEngine()
    private val systemAppStatsProvider = SystemAppStatsProvider(
        context = application,
        rootShellHelper = rootShellHelper,
        nativeEngine = nativeEngine
    )
    private val catalogStore = ArchiveCatalogStore(
        File(application.filesDir, "cratebackup_catalog.json")
    )
    private val failureStore = BackupFailureStore(
        File(application.filesDir, "cratebackup_failures.json")
    )
    private val safMirrorHelper = SafMirrorHelper(application)
    private val lanDiscoveryManager = LanDiscoveryManager(application, nativeEngine)
    private val lanPinStore = LanPinStore(application)
    private val pipelineRepository = BackupPipelineRepository(
        workCacheDir = File(application.cacheDir, "cratebackup_work"),
        nativeEngine = nativeEngine,
        rootShellHelper = rootShellHelper,
        catalogStore = catalogStore,
        safMirrorHelper = safMirrorHelper,
        extendedDataBackupService = extendedDataBackupService,
        nativeLibraryDir = application.applicationInfo.nativeLibraryDir?.let(::File)
    )

    private val initialPinnedPeer = lanPinStore.loadPinnedPeer()
    private val initialTargetPairingCode = lanPinStore.loadTargetPairingCode()
    private val initialReceiverPairingCode = lanPinStore.loadOrCreateReceiverPairingCode()
    private val initialAllowDirectLan = lanPinStore.loadAllowDirectLan()
    private val initialWifiDirectEnabled = lanPinStore.loadWifiDirectEnabled()
    private val sendSpeedSmoother = TransferSpeedSmoother()
    private val recvSpeedSmoother = TransferSpeedSmoother()

    private val wifiDirectManager = WifiDirectManager(application) { connected, isOwner, ownerIp, status, peers ->
        _uiState.update { state ->
            val shouldFillOwner = connected && !isOwner && ownerIp.isNotBlank() && state.lanState.wifiDirectEnabled
            state.copy(
                lanState = state.lanState.copy(
                    wifiDirectConnected = connected,
                    wifiDirectIsGroupOwner = isOwner,
                    wifiDirectGroupOwnerIp = ownerIp,
                    wifiDirectStatus = status,
                    wifiDirectPeers = peers,
                    targetHost = if (shouldFillOwner) ownerIp else state.lanState.targetHost
                )
            )
        }
    }

    private val _uiState = MutableStateFlow(
        CrateBackupUiState(
            selectedPackages = initialBackupSelection.selectedAppKeys,
            selectedExtendedTypes = initialBackupSelection.selectedExtendedTypes,
            batteryOptimizationIgnored = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(application),
            lanState = LanTransferState(
                localIp = LanDiscoveryManager.resolveLocalIpv4(),
                pairingCode = initialReceiverPairingCode,
                allowDirectLan = initialAllowDirectLan,
                wifiDirectEnabled = initialWifiDirectEnabled,
                pinnedPeer = initialPinnedPeer,
                targetHost = initialPinnedPeer?.host.orEmpty(),
                targetPort = initialPinnedPeer?.port ?: 45872,
                targetPairingCode = initialTargetPairingCode,
                discoveredPeers = listOfNotNull(initialPinnedPeer)
            ),
            rustEngineVersion = nativeEngine.engineVersion()
        )
    )

    /**
     * 对外暴露的只读界面状态流。
     */
    val uiState: StateFlow<CrateBackupUiState> = _uiState.asStateFlow()

    private var backupJob: Job? = null
    private var currentCancelFlagFile: File? = null
    private var currentBackupCancelRequested: java.util.concurrent.atomic.AtomicBoolean? = null
    private var batchRestoreJob: Job? = null
    private var currentRestoreCancelFlagFile: File? = null
    private var appsScanJob: Job? = null
    private var archivesRefreshJob: Job? = null
    private var dataSizeJob: Job? = null
    private var lanScanJob: Job? = null
    private var lanReceiveJob: Job? = null
    private var lanBeaconJob: Job? = null
    private var lanSendJob: Job? = null
    private var currentLanCancelFlagFile: File? = null
    private var currentLanSendCancelFlagFile: File? = null
    private var ftpTransferJob: Job? = null
    private var cloudTransferJob: Job? = null
    private var benchmarkJob: Job? = null
    private var verificationJob: Job? = null
    private var lastIncludeSystemApps: Boolean? = null
    /** 记录最近处理的本地目录与 SAF 来源；任一变化都会刷新归档恢复列表。 */
    private var lastBackupDirPath: String? = null
    /** 记录最近授权的 SAF 目录；重新选择外部目录后同步导入其中的归档。 */
    private var lastBackupDirTreeUri: String? = null

    init {
        observeSettings()
        checkRootStatus()
        // 归档列表的首次刷新由 observeSettings() 的初始快照统一触发，避免冷启动重复扫描。
    }

    /**
     * 订阅 DataStore 配置变更；系统应用过滤条件变化时重扫应用列表，本地备份目录或 SAF 来源变化时刷新归档列表。
     * 收集工作由 ViewModel 生命周期内的协程执行，界面销毁后随作用域取消。
     *
     * @return 无返回值；协程由 ViewModel 作用域管理。
     */
    private fun observeSettings() {
        viewModelScope.launch {
            settingsRepository.settingsFlow
                .distinctUntilChanged()
                .collect { settings ->
                    val shouldRefreshApps = lastIncludeSystemApps == null ||
                        lastIncludeSystemApps != settings.includeSystemApps
                    val shouldRefreshArchives = lastBackupDirPath == null ||
                        lastBackupDirPath != settings.backupDirPath ||
                        lastBackupDirTreeUri != settings.backupDirTreeUri
                    lastIncludeSystemApps = settings.includeSystemApps
                    lastBackupDirPath = settings.backupDirPath
                    lastBackupDirTreeUri = settings.backupDirTreeUri

                    _uiState.update { state ->
                        state.copy(settings = settings)
                    }
                    if (shouldRefreshApps) {
                        refreshApps()
                    }
                    if (shouldRefreshArchives) {
                        refreshArchives()
                    }
                }
        }
    }

    /**
     * 完成首次启动引导，异步复核 Root 后保存目录、主题与可选定时策略。
     * 复核失败时保留旧配置，通知引导页返回授权或目录选择步骤。
     * @param customDirPath 可选自定义本地路径。
     * @param treeUri 可选 SAF 目录树 URI 字符串。
     * @param themeStyle 用户选定的界面主题风格（默认取当前配置值）。
     * @param keepAliveEnabled 是否开启后台保活前台通知（引导第三步可选）。
     * @param enableAutoSchedule 是否开启夜间自动增量备份（引导第三步可选）。
     * @param onFailure 主线程失败回调，传递安全提示，第二个参数表示是否应返回目录选择。
     */
    fun completeOobe(
        customDirPath: String?,
        treeUri: String?,
        themeStyle: AppThemeStyle = uiState.value.settings.themeStyle,
        keepAliveEnabled: Boolean = false,
        enableAutoSchedule: Boolean = false,
        onFailure: ((String, Boolean) -> Unit)? = null
    ) {
        viewModelScope.launch {
            val permissionCheck = verifyOobeModePermission()
            if (!permissionCheck.isAllowed) {
                val reason = permissionCheck.reason ?: "请先授予 Root 权限"
                onFailure?.invoke(reason, false)
                return@launch
            }
            val resolvedDirPath = BackupDirectoryAccess.prepare(
                getApplication<Application>(), rootShellHelper, customDirPath, treeUri
            )
            if (resolvedDirPath == null) {
                onFailure?.invoke(BackupDirectoryAccess.UNAVAILABLE, true)
                return@launch
            }
            try {
                settingsRepository.completeOobe(resolvedDirPath, treeUri, themeStyle)
            } catch (_: java.io.IOException) {
                onFailure?.invoke("保存设置失败，请检查可用空间后重试", true)
                return@launch
            }
            if (keepAliveEnabled) {
                updateKeepAliveConfig(true)
            }
            if (enableAutoSchedule) {
                updateScheduleConfig(_uiState.value.settings.scheduleConfig.copy(enabled = true))
            }
            _uiState.update { it.copy(toastMessage = "Root 已就绪，欢迎使用 CrateBackup") }
        }
    }

    /**
     * 引导继续或启动备份前在 IO 调度器执行 su 复核，授权改变时刷新应用列表。
     * @return 本次实际权限检查结果，授权失效时禁止继续。
     */
    suspend fun verifyOobeModePermission(): OobeModePermissionCheck {
        val previous = _uiState.value.rootAvailable
        val available = withContext(Dispatchers.IO) { rootShellHelper.isRootAvailable() }
        _uiState.update { it.copy(rootAvailable = available) }
        if (available != previous) refreshApps()
        return checkRootPermission(available)
    }

    /**
     * 刷新系统电池优化白名单状态（用户从系统设置页返回后调用）。
     */
    fun refreshBatteryOptimizationStatus() {
        val ignored = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(getApplication())
        _uiState.update { it.copy(batteryOptimizationIgnored = ignored) }
    }

    /**
     * 立即切换并持久化界面主题风格（支持 OOBE 第一步实时预览与设置页随时切换）。
     *
     * @param style 目标主题风格（卡通纸箱工坊或 Material Design 3）。
     */
    fun updateThemeStyle(style: AppThemeStyle) {
        _uiState.update { state ->
            state.copy(settings = state.settings.copy(themeStyle = style))
        }
        viewModelScope.launch {
            settingsRepository.updateThemeStyle(style)
        }
    }

    /**
     * 切换并持久化「动画显示模糊照片缩略图」开关（默认开启）。
     *
     * 关闭后，打包与解包动画安全降级为各扩展数据类别专属矢量图标与 4×4 配色网格，不再从相册或解包目录采样缩略图。
     *
     * @param enabled 是否在打包/解包舞台动画中展示隐私模糊缩略图轮播。
     */
    fun updateShowMediaThumbnailsInAnimation(enabled: Boolean) {
        _uiState.update { state ->
            state.copy(settings = state.settings.copy(showMediaThumbnailsInAnimation = enabled))
        }
        viewModelScope.launch {
            settingsRepository.updateShowMediaThumbnailsInAnimation(enabled)
        }
    }

    /**
     * 异步检测当前设备是否具备可用的 Root（`su`）权限；若权限状态发生变化则自动刷新多用户分身列表。
     */
    fun checkRootStatus() {
        viewModelScope.launch { verifyOobeModePermission() }
    }

    /**
     * 在恢复协程启动后复核实际授权，避免 ColorOS 收回权限后仍按缓存状态进入解包流程。
     * @return 授权有效时返回真，否则同步结束进度页并显示失败原因，取消异常交给调用者。
     */
    private suspend fun checkRestorePermission(): Boolean {
        if (verifyOobeModePermission().isAllowed) return true
        val message = "Root 授权已失效，已停止恢复"
        _uiState.update { state ->
            state.copy(
                restoreState = state.restoreState.copy(
                    isRunning = false,
                    isEngineFinished = true,
                    stage = RestoreStage.FAILED,
                    message = message
                ),
                toastMessage = message
            )
        }
        return false
    }

    /**
     * 两阶段高性能扫描已安装应用列表：
     * 1. 第一阶段瞬间加载包元数据与 APK 本体大小（不解码图标），立即解除加载态供用户浏览；
     * 2. 第二阶段在 `Dispatchers.IO` 后台复用 Android 系统设置底层统计（`StorageStatsManager` /
     *    `/data/system/diskstats_cache.json`）并交由 Rust 引擎聚合，毫秒级回填 `dataSizeBytes` 与 `estimatedSizeBytes`。
     */
    fun refreshApps() {
        appsScanJob?.cancel()
        dataSizeJob?.cancel()
        appsScanJob = viewModelScope.launch {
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
                    state.copy(
                        apps = scanResult.apps,
                        availableUsers = scanResult.availableUsers,
                        isLoadingApps = false,
                        // 保留当前扫描筛选范围之外的已选项，例如暂未显示的系统应用，供再次切回分类后使用。
                        selectedPackages = state.selectedPackages
                    )
                }

                // 第二阶段：复用系统设置配额/缓存 + Rust 原生聚合引擎毫秒级回填真实应用数据体积
                dataSizeJob = viewModelScope.launch(Dispatchers.IO) {
                    val measuredSizes = runCatching {
                        systemAppStatsProvider.measureAppDataSizes(
                            apps = scanResult.apps,
                            rootAvailable = rootReady
                        )
                    }.getOrDefault(emptyMap())

                    _uiState.update { state ->
                        val updatedApps = state.apps.map { app ->
                            val dataBytes = measuredSizes[app.appKey] ?: 0L
                            app.copy(
                                dataSizeBytes = dataBytes,
                                estimatedSizeBytes = app.apkSizeBytes + dataBytes
                            )
                        }
                        state.copy(apps = updatedApps)
                    }
                }
            } else {
                _uiState.update { it.copy(isLoadingApps = false) }
            }
        }
    }

    /**
     * 在 IO 协程中刷新历史归档和备份批次；无传输任务时扫描本地目录及已授权的 SAF 目录，将遗漏的 `.cbak` 纳入恢复仓库。
     * 传输中只读现有索引。Root 模式按当前选定目录直接枚举和校验，失败时回退到普通可读文件。
     *
     * @return 无返回值；异步任务由 ViewModel 作用域管理。
     */
    fun refreshArchives() {
        archivesRefreshJob?.cancel()
        archivesRefreshJob = viewModelScope.launch(Dispatchers.IO) {
            val settings = _uiState.value.settings
            val transferInProgress = _uiState.value.lanState.isReceiving ||
                _uiState.value.cloudState.isTransferring ||
                _uiState.value.ftpState.isTransferring
            val records = if (transferInProgress) {
                catalogStore.loadRecords(pruneMissing = true)
            } else {
                // 优先扫描本地备份目录，确保本地主归档先于 SAF 缓存副本进入索引，避免产生双份记录。
                pipelineRepository.importUnindexedArchives(
                    directory = File(settings.backupDirPath),
                    passphrase = settings.defaultPassphrase.takeIf { it.isNotEmpty() },
                    settings = settings
                )
                val currentRecords = catalogStore.loadRecords(pruneMissing = true)
                // Root 直写外置卷时，归档已在目标卷就地登记；跳过 SAF 复制导入避免产生双份大文件与重复索引。
                val rootDirectSameDir = settings.mode == BackupMode.ROOT &&
                    RootStoragePathResolver.isRootManagedPath(settings.backupDirPath) &&
                    !settings.backupDirTreeUri.isNullOrBlank() &&
                    RootStoragePathResolver.resolve(settings.backupDirTreeUri) == settings.backupDirPath
                if (!rootDirectSameDir && !settings.backupDirTreeUri.isNullOrBlank()) {
                    val safCacheRoot = File(
                        getApplication<Application>().filesDir,
                        ArchiveImportSupport.SAF_CACHE_DIR_NAME
                    )
                    val importedSafArchives = safMirrorHelper.importArchivesFromTree(
                        treeUriString = settings.backupDirTreeUri,
                        importRoot = safCacheRoot,
                        shouldSkip = { name, sizeBytes ->
                            // 仅在本地/Root 主记录已覆盖该文件名与字节数时跳过复制与导入，
                            // 既消除重复条目，又避免无意义的 GB 级缓存拷贝。
                            ArchiveImportSupport.matchesExistingRecord(
                                fileName = name,
                                fileSizeBytes = sizeBytes,
                                existingRecords = currentRecords,
                                preferNonSafCache = true
                            )
                        }
                    )
                    val knownPaths = currentRecords
                        .mapTo(HashSet()) { record ->
                            runCatching { File(record.archivePath).canonicalPath }
                                .getOrDefault(record.archivePath)
                        }
                    importedSafArchives
                        .filter { file ->
                            runCatching { file.canonicalPath }.getOrDefault(file.absolutePath) !in knownPaths
                        }
                        .forEach { file ->
                            pipelineRepository.importArchiveFile(
                                file = file,
                                passphrase = settings.defaultPassphrase.takeIf { it.isNotEmpty() }
                            )
                        }
                }
                // 自动清理旧版本已落盘的 SAF 镜像重复条目，并剔除失效路径。
                catalogStore.deduplicateRecords()
                    .let { catalogStore.loadRecords(pruneMissing = true) }
            }
            updateArchivesState(records, failureStore.loadRecords())
        }
    }

    /**
     * 验证收到的归档并登记到目录索引，再刷新恢复列表状态。
     * 文件校验、索引读写由仓库在 IO 调度器串行执行；无效或尚未就绪的文件返回 `null`，不会加入列表。
     *
     * @param file 已接收或下载到本机的文件。
     * @return 成功登记的归档记录；非归档文件或验证失败时返回 `null`。
     */
    private suspend fun importReceivedArchive(file: File): ArchiveRecord? {
        val settings = _uiState.value.settings
        val record = pipelineRepository.importArchiveFile(
            file = file,
            passphrase = settings.defaultPassphrase.takeIf { it.isNotEmpty() }
        ) ?: return null
        updateArchivesState(catalogStore.loadRecords(pruneMissing = true))
        return record
    }

    /**
     * 同步更新平铺归档列表、按批次聚合的 [BackupSession] 列表，并裁剪已失效的还原勾选 ID。
     *
     * @param records 最新归档记录列表。
     */
    private fun updateArchivesState(
        records: List<ArchiveRecord>,
        failures: List<BackupFailureRecord>? = null
    ) {
        val validIds = records.mapTo(HashSet()) { it.id }
        _uiState.update { state ->
            val currentFailures = failures ?: state.backupFailures
            val sessions = groupArchivesIntoSessions(records, currentFailures)
            val activeSessionStillExists = state.activeRestoreSessionId != null &&
                sessions.any { it.sessionId == state.activeRestoreSessionId }
            state.copy(
                archives = records,
                backupFailures = currentFailures,
                backupSessions = sessions,
                activeRestoreSessionId = if (activeSessionStillExists) state.activeRestoreSessionId else null,
                selectedRestoreIds = state.selectedRestoreIds.intersect(validIds)
            )
        }
    }

    /**
     * 更新失败明细列表并同步重建按批次聚合的会话视图状态。
     *
     * @param failures 最新持久化的备份失败记录列表。
     */
    private fun updateFailureState(failures: List<BackupFailureRecord>) {
        _uiState.update { state ->
            state.copy(
                backupFailures = failures,
                backupSessions = groupArchivesIntoSessions(state.archives, failures)
            )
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
     * 更新应用列表的排序字段（按大小或按名称）。
     *
     * @param field 目标排序字段。
     */
    fun updateSortField(field: AppSortField) {
        _uiState.update { it.copy(sortField = field) }
    }

    /**
     * 显式更新应用列表的排序方向（降序或升序）。
     *
     * @param direction 目标排序方向。
     */
    fun updateSortDirection(direction: SortDirection) {
        _uiState.update { it.copy(sortDirection = direction) }
    }

    /**
     * 在降序与升序之间一键切换应用列表的排序方向。
     */
    fun toggleSortDirection() {
        _uiState.update { state ->
            val next = if (state.sortDirection == SortDirection.DESC) {
                SortDirection.ASC
            } else {
                SortDirection.DESC
            }
            state.copy(sortDirection = next)
        }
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
        persistBackupSelections()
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
        persistBackupSelections()
    }

    /**
     * 清空当前所有已勾选的应用实例。
     */
    fun clearSelection() {
        if (_uiState.value.activeBackup.isRunning) return
        _uiState.update { it.copy(selectedPackages = emptySet()) }
        persistBackupSelections()
    }

    /**
     * 切换主备份流程第二步中单项扩展数据（联系人/短信/通话记录/Wi-Fi/桌面布局/笔记/录音/相册照片/相册视频）的勾选状态。
     *
     * 若传入历史合并类型 `PHOTOS_VIDEOS`，自动展开为 [ExtendedDataType.PHOTOS] 与 [ExtendedDataType.VIDEOS] 同步切换。
     *
     * @param type 目标扩展数据类型。
     */
    fun toggleExtendedBackupType(type: ExtendedDataType) {
        if (_uiState.value.activeBackup.isRunning) return
        val expandedTypes = ExtendedDataType.expandLegacyType(type)
        _uiState.update { state ->
            val updated = state.selectedExtendedTypes.toMutableSet()
            val allSelected = expandedTypes.all { it in updated }
            if (allSelected) {
                updated.removeAll(expandedTypes.toSet())
            } else {
                updated.addAll(expandedTypes)
            }
            state.copy(selectedExtendedTypes = updated)
        }
        persistBackupSelections()
    }

    /**
     * 清空当前已勾选的全部扩展数据类型。
     */
    fun clearExtendedBackupTypes() {
        if (_uiState.value.activeBackup.isRunning) return
        _uiState.update { it.copy(selectedExtendedTypes = emptySet()) }
        persistBackupSelections()
    }

    /**
     * 将界面当前应用与扩展数据勾选集合写入本地私有存储，便于下次启动继续备份。
     * SharedPreferences 使用异步 apply，不阻塞主线程；保存失败时当前内存选择仍可继续使用。
     */
    private fun persistBackupSelections() {
        val state = _uiState.value
        backupSelectionStore.save(state.selectedPackages, state.selectedExtendedTypes)
    }

    /**
     * 切换单个应用是否备份「APP本体（APK）」。
     *
     * 若取消本体将导致本体与数据同时为 `false`，则阻止取消并提示“至少保留本体或数据其中一项”。
     *
     * @param appKey 目标应用多用户唯一键（`"$userId:$packageName"`）。
     */
    fun toggleAppBackupApk(appKey: String) {
        if (_uiState.value.activeBackup.isRunning) return
        _uiState.update { state ->
            val current = state.scopeFor(appKey)
            val nextApk = !current.includeApk
            if (!nextApk && !current.includeData) {
                return@update state.copy(toastMessage = "至少保留本体或数据其中一项")
            }
            state.copy(
                appBackupScopes = state.appBackupScopes + (appKey to current.copy(includeApk = nextApk))
            )
        }
    }

    /**
     * 切换单个应用是否备份「APP数据」。
     *
     * 若取消数据将导致本体与数据同时为 `false`，则阻止取消并提示“至少保留本体或数据其中一项”。
     *
     * @param appKey 目标应用多用户唯一键（`"$userId:$packageName"`）。
     */
    fun toggleAppBackupData(appKey: String) {
        if (_uiState.value.activeBackup.isRunning) return
        _uiState.update { state ->
            val current = state.scopeFor(appKey)
            val nextData = !current.includeData
            if (!current.includeApk && !nextData) {
                return@update state.copy(toastMessage = "至少保留本体或数据其中一项")
            }
            state.copy(
                appBackupScopes = state.appBackupScopes + (appKey to current.copy(includeData = nextData))
            )
        }
    }

    /**
     * 为当前分类及搜索条件下的所有可见应用一键批量设置备份内容预设（如本体+数据 / 仅数据 / 仅本体）。
     *
     * @param includeApk 是否包含 APP 本体。
     * @param includeData 是否包含 APP 数据。
     */
    fun applyScopeToVisibleApps(includeApk: Boolean, includeData: Boolean) {
        if (_uiState.value.activeBackup.isRunning) return
        if (!includeApk && !includeData) {
            _uiState.update { it.copy(toastMessage = "至少保留本体或数据其中一项") }
            return
        }
        _uiState.update { state ->
            val visibleApps = filterApps(state.apps, state.selectedCategory, state.searchQuery)
            val updatedScopes = state.appBackupScopes.toMutableMap()
            val targetScope = AppBackupScope(includeApk = includeApk, includeData = includeData)
            visibleApps.forEach { app ->
                updatedScopes[app.appKey] = targetScope
            }
            state.copy(appBackupScopes = updatedScopes)
        }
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
        // 兼容历史合并类型 PHOTOS_VIDEOS：按可选项顺序过滤并展开为独立 PHOTOS / VIDEOS。
        val expandedSelectedExtended = snapshot.selectedExtendedTypes
            .flatMap { ExtendedDataType.expandLegacyType(it) }
            .toSet()
        val selectedExtended = ExtendedDataType.selectableEntries.filter { it in expandedSelectedExtended }
        if (selectedApps.isEmpty() && selectedExtended.isEmpty()) {
            _uiState.update { it.copy(toastMessage = "请先选择至少一个应用或扩展数据再开始打包") }
            return
        }

        val settings = snapshot.settings
        val effectivePassphrase = passphraseOverride?.takeIf { it.isNotEmpty() }
            ?: settings.defaultPassphrase.takeIf { it.isNotEmpty() }
        if (settings.encryptionEnabled && effectivePassphrase.isNullOrEmpty()) {
            _uiState.update { it.copy(toastMessage = "已开启加密备份，请先输入加密口令") }
            return
        }
        if (!snapshot.rootAvailable) {
            _uiState.update { it.copy(toastMessage = "请授予 Root 权限后在设置中重新检测") }
            return
        }

        val cancelDir = File(getApplication<Application>().cacheDir, "cratebackup_cancel").apply {
            if (!exists()) mkdirs()
        }
        val batchStartMs = System.currentTimeMillis()
        val cancelFlag = File(cancelDir, "cancel_$batchStartMs.flag")
        val cancelRequested = java.util.concurrent.atomic.AtomicBoolean(false)
        currentCancelFlagFile = cancelFlag
        currentBackupCancelRequested = cancelRequested

        val resolvedScopes = selectedApps.associate { it.appKey to snapshot.scopeFor(it.appKey) }
        val sessionId = "batch_$batchStartMs"
        val sessionLabel = SimpleDateFormat("yyyy-MM-dd HH:mm 备份", Locale.getDefault())
            .format(Date(batchStartMs))
        val totalItemsCount = selectedApps.size + selectedExtended.size
        // 为本次选中的扩展数据预填专属 4×4 配色兜底帧；相册照片/视频若开启开关，将在后台实时替换为模糊缩略图帧。
        val initialExtendedFrames = selectedExtended.associate { extType ->
            ExtendedAnimationVisualProvider.extendedStageKey(extType) to
                ExtendedAnimationVisualProvider.defaultFallbackFrames(extType)
        }
        // 同步置位运行态，防止加载图标期间重复点击触发第二个并发批次。
        _uiState.update {
            it.copy(
                activeBackup = ActiveBackupState(
                    isRunning = true,
                    totalApps = totalItemsCount,
                    statusMessage = "正在准备备份...",
                    extendedVisualFrames = initialExtendedFrames
                ),
                activeBackupMainKey = null,
                activeBackupFastTrackKeys = emptySet(),
                extendedEstimatedSizes = emptyMap()
            )
        }

        val finishNotificationSent = java.util.concurrent.atomic.AtomicBoolean(false)
        fun sendTerminalNotificationOnce() {
            if (!finishNotificationSent.compareAndSet(false, true)) return
            val state = _uiState.value
            val backup = state.activeBackup
            val completedCount = backup.completedPackages.size
            val failedCount = backup.failedPackages.size
            // 从当前失败映射与已知应用/历史记录解析可读应用名，让通知栏直接提示失败软件。
            val failedAppSummary = if (failedCount > 0) {
                val knownAppsByKey = state.apps.associateBy { it.appKey }
                val failedRecords = BackupFailureDetails.mapActiveFailuresToRecords(
                    failedPackages = backup.failedPackages,
                    knownApps = knownAppsByKey,
                    persistedFailures = state.backupFailures,
                    backupMode = state.settings.mode
                )
                BackupFailureDetails.buildFailureSummaryText(failedRecords.map { it.appName })
            } else {
                ""
            }
            val failedSuffix = if (failedAppSummary.isNotEmpty()) " · $failedAppSummary" else ""
            val statusText = when (backup.stage) {
                BackupStage.COMPLETED -> "备份完成：成功 $completedCount 个，失败 $failedCount 个$failedSuffix"
                BackupStage.FAILED -> "备份失败：成功 $completedCount 个，失败 $failedCount 个$failedSuffix" +
                    backup.statusMessage.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                BackupStage.CANCELLED -> "备份已取消：成功 $completedCount 个，失败 $failedCount 个$failedSuffix" +
                    backup.statusMessage.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                else -> backup.statusMessage.ifBlank { "备份任务已结束" }
            }
            KeepAliveForegroundService.finishBackupProgress(
                context = getApplication<Application>(),
                statusText = statusText,
                themeStyle = state.settings.themeStyle,
                keepAliveEnabled = state.settings.keepAliveConfig.enabled
            )
        }

        backupJob = viewModelScope.launch {
            val completed = ConcurrentHashMap.newKeySet<String>()
            val failed = ConcurrentHashMap<String, String>()
            val inProgressFractions = ConcurrentHashMap<String, Float>()
            val transientFailures = ConcurrentHashMap<Pair<String, String>, BackupFailureRecord>()
            val sampledExtendedFrames = ConcurrentHashMap<String, List<ExtendedVisualFrame>>(initialExtendedFrames)
            val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
            val processedBytes = AtomicLong(0L)
            val compressedBytes = AtomicLong(0L)
            val extendedEstimatedBytes = AtomicLong(0L)
            var terminalStateWritten = false
            var mediaThumbSamplingJob: Job? = null
            var extendedEstimateJob: Job? = null

            /**
             * 统一检测本批次是否已收到取消信号（内存原子标志与磁盘取消标志任一命中即生效，消除异步写文件竞态）。
             */
            fun isCancelRequested(): Boolean {
                if (cancelled.get() || cancelRequested.get() || cancelFlag.exists()) {
                    cancelled.set(true)
                    return true
                }
                return false
            }

            fun mergeTransientFailures(records: List<BackupFailureRecord>): List<BackupFailureRecord> {
                return (records + transientFailures.values)
                    .associateBy { it.sessionId to it.appKey }
                    .values
                    .sortedByDescending { it.createdAtEpochMs }
            }

            try {
                // 授权可能在用户选择应用后被系统收回，先复核再开始预热和数据导出。
                check(verifyOobeModePermission().isAllowed) { "Root 授权已失效，请重新授权" }
                check(BackupDirectoryAccess.ready(getApplication<Application>(), rootShellHelper, settings)) {
                    BackupDirectoryAccess.UNAVAILABLE
                }
                // 若选中了扩展数据，异步估算其待备份体积（含相册照片/视频）并并入批次总计，不阻塞主备份启动。
                if (selectedExtended.isNotEmpty()) {
                    extendedEstimateJob = launch(Dispatchers.IO) {
                        val sizeMap = LinkedHashMap<ExtendedDataType, Long>(selectedExtended.size)
                        var totalExtBytes = 0L
                        for (extType in selectedExtended) {
                            if (isCancelRequested() || !isActive) break
                            val est = runCatching {
                                extendedDataBackupService.estimateSingleExtendedData(
                                    type = extType,
                                    rootAvailable = snapshot.rootAvailable
                                )
                            }.getOrNull()
                            val bytes = est?.estimatedSizeBytes?.coerceAtLeast(0L) ?: 0L
                            if (bytes > 0L) {
                                sizeMap[extType] = bytes
                                totalExtBytes += bytes
                            }
                        }
                        if (totalExtBytes > 0L && !isCancelRequested() && isActive) {
                            extendedEstimatedBytes.set(totalExtBytes)
                            _uiState.update { state ->
                                if (!state.activeBackup.isRunning) {
                                    state
                                } else {
                                    state.copy(extendedEstimatedSizes = sizeMap.toMap())
                                }
                            }
                        }
                    }
                }

                // 若开启缩略图开关且选中了相册照片/视频，在后台 Dispatchers.IO 实时零落盘采样模糊缩略图帧（严格遵守用户排除文件夹配置）。
                val mediaThumbTypes = if (settings.showMediaThumbnailsInAnimation && settings.workshop.mode != WorkshopMode.OFF) {
                    selectedExtended.filter { it == ExtendedDataType.PHOTOS || it == ExtendedDataType.VIDEOS }
                } else {
                    emptyList()
                }
                if (mediaThumbTypes.isNotEmpty()) {
                    mediaThumbSamplingJob = launch(Dispatchers.IO) {
                        for (mediaType in mediaThumbTypes) {
                            if (isCancelRequested() || !isActive) break
                            val mediaKind = when (mediaType) {
                                ExtendedDataType.PHOTOS -> MediaKind.PHOTOS
                                ExtendedDataType.VIDEOS -> MediaKind.VIDEOS
                                else -> null
                            }
                            val excludedFolders = if (mediaKind != null) {
                                try {
                                    ExtendedDataSourceStore.excludedMediaFolders(getApplication(), mediaKind)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (err: Throwable) {
                                    // 排除列表损坏时采取失败关闭策略，跳过缩略图采样避免泄露已排除的隐私目录。
                                    Log.w(
                                        "CrateBackup.Backup",
                                        "读取媒体排除目录失败，跳过缩略图采样: ${err.javaClass.simpleName}"
                                    )
                                    null
                                }
                            } else {
                                emptySet()
                            }
                            val frames = if (excludedFolders == null) {
                                ExtendedAnimationVisualProvider.defaultFallbackFrames(mediaType)
                            } else {
                                try {
                                    ExtendedAnimationVisualProvider.sampleMediaStoreFrames(
                                        context = getApplication(),
                                        type = mediaType,
                                        showThumbnails = true,
                                        excludedFolders = excludedFolders
                                    )
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    ExtendedAnimationVisualProvider.defaultFallbackFrames(mediaType)
                                }
                            }
                            val stageKey = ExtendedAnimationVisualProvider.extendedStageKey(mediaType)
                            sampledExtendedFrames[stageKey] = frames
                            if (!isCancelRequested() && isActive) {
                                _uiState.update { state ->
                                    if (!state.activeBackup.isRunning) {
                                        state
                                    } else {
                                        state.copy(
                                            activeBackup = state.activeBackup.copy(
                                                extendedVisualFrames = state.activeBackup.extendedVisualFrames +
                                                    (stageKey to frames)
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                val enrichedApps = appScanner.enrichSelectedAppsIcons(selectedApps)
                val enrichedMap = enrichedApps.associateBy { it.appKey }
                _uiState.update { state -> state.copy(apps = state.apps.map { enrichedMap[it.appKey] ?: it }) }
                /**
                 * 仅统计选中的 APK 和数据，避免仅备份安装包时被未勾选的私有数据拖入大应用队列。
                 *
                 * @param app 已扫描的应用元数据。
                 * @return 选中内容的已知字节数，数据尚未统计时返回零供调度器保守限流。
                 */
                fun selectedBytes(app: AppItem): Long {
                    val scope = resolvedScopes[app.appKey] ?: AppBackupScope()
                    if (scope.includeData && app.dataSizeBytes < 0L) return 0L
                    return (if (scope.includeApk) app.apkSizeBytes.coerceAtLeast(0L) else 0L) +
                        (if (scope.includeData) app.dataSizeBytes else 0L)
                }
                val appEstimatedTotal = enrichedApps.sumOf { selectedBytes(it) }
                fun currentBatchEstimatedTotalBytes(): Long =
                    appEstimatedTotal + extendedEstimatedBytes.get().coerceAtLeast(0L)

                fun currentBatchProgressFraction(): Float {
                    // 先读取进行中项快照，再排除已终结项，确保刚完成的项目不会被重复计入进度。
                    val activeSnapshot = inProgressFractions.toMap()
                    val terminalKeys = completed.toSet() + failed.keys.toSet()
                    val activeFraction = activeSnapshot.entries
                        .filterNot { it.key in terminalKeys }
                        .sumOf { it.value.toDouble() }
                    return ((terminalKeys.size + activeFraction) / totalItemsCount.coerceAtLeast(1))
                        .toFloat()
                        .coerceIn(0f, 1f)
                }

                /** 汇总后台终态，保留调度器已发布而单项回调尚未写入的结果，避免并发完成时计数倒退。 */
                fun syncBatchProgress() {
                    _uiState.update { state ->
                        state.copy(
                            activeBackup = state.activeBackup.copy(
                                batchProgressFraction = maxOf(
                                    state.activeBackup.batchProgressFraction,
                                    currentBatchProgressFraction()
                                ),
                                completedPackages = state.activeBackup.completedPackages + completed,
                                failedPackages = state.activeBackup.failedPackages + failed
                            )
                        )
                    }
                }

                suspend fun recordFailure(
                    appKey: String,
                    packageName: String,
                    appName: String,
                    userId: Int,
                    userLabel: String,
                    reason: String
                ) {
                    val safeReason = BackupFailureDetails.sanitizeFailureReason(reason)
                    failed[appKey] = safeReason
                    completed.remove(appKey)
                    inProgressFractions.remove(appKey)
                    val failure = BackupFailureRecord(
                        appKey = appKey,
                        packageName = packageName,
                        appName = appName,
                        userId = userId,
                        userLabel = userLabel,
                        sessionId = sessionId,
                        sessionLabel = sessionLabel,
                        createdAtEpochMs = System.currentTimeMillis(),
                        backupMode = settings.mode,
                        reason = safeReason,
                        possibleCause = possibleCauseFor(safeReason)
                    )
                    val persistedFailures = try {
                        failureStore.upsert(failure).also {
                            transientFailures.remove(sessionId to appKey)
                        }
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        transientFailures[sessionId to appKey] = failure
                        _uiState.update {
                            it.copy(toastMessage = "失败明细暂时无法写入本地索引，当前仍保留在备份记录中：${error.message ?: "存储错误"}")
                        }
                        _uiState.value.backupFailures
                    }
                    updateFailureState(mergeTransientFailures(persistedFailures))
                    syncBatchProgress()
                }

                // 每批冻结用户并发设置，调度器在领取新任务前复核系统压力。
                if (enrichedApps.isNotEmpty() && !isCancelRequested()) {
                    val lastProgressUiEmitNanos = AtomicLong(0L)
                    val uiEmitIntervalNanos = 40_000_000L
                    val dualTrackResult = DualTrackBackupScheduler(
                        policy = BatchConcurrency(getApplication<Application>(), settings),
                        estimateBytes = ::selectedBytes
                    ).execute(
                        apps = enrichedApps,
                        cancelCheck = { isCancelRequested() },
                        onProgress = { progressSnapshot ->
                            val latestState = progressSnapshot.latestState
                            val latestApp = progressSnapshot.latestApp
                            if (latestApp != null && latestState != null) {
                                val reportedFraction = latestState.progressFraction.coerceIn(0f, 1f)
                                inProgressFractions.compute(latestApp.appKey) { _, previous ->
                                    maxOf(previous ?: 0f, reportedFraction)
                                }
                            }
                            val cancellingNow = isCancelRequested() || progressSnapshot.cancelled
                            val nowNanos = System.nanoTime()
                            val isBoundaryEvent = latestState == null || cancellingNow
                            if (!isBoundaryEvent) {
                                val prevNanos = lastProgressUiEmitNanos.get()
                                if ((nowNanos - prevNanos) < uiEmitIntervalNanos ||
                                    !lastProgressUiEmitNanos.compareAndSet(prevNanos, nowNanos)
                                ) {
                                    return@execute
                                }
                            } else {
                                lastProgressUiEmitNanos.set(nowNanos)
                            }

                            val appsWeightedFraction =
                                (progressSnapshot.overallProgressFraction * enrichedApps.size) /
                                    totalItemsCount.coerceAtLeast(1)
                            val activeCount = progressSnapshot.activeKeys.size
                            val completedSnapshot = completed.toSet() + progressSnapshot.completedKeys
                            val failedSnapshot = failed.toMap() + progressSnapshot.failedKeys
                            val finishedCount = completedSnapshot.size + failedSnapshot.size
                            val primaryMainApp = progressSnapshot.activeMainApp
                            val primaryMainState = progressSnapshot.activeMainState
                            val batchProcessedNow = processedBytes.get() + progressSnapshot.inFlightBytesProcessed
                            val batchTotalNow = maxOf(
                                currentBatchEstimatedTotalBytes(),
                                processedBytes.get() + progressSnapshot.inFlightTotalBytes
                            )
                            _uiState.update { state ->
                                val prevActive = state.activeBackup
                                // 主线负责展示切片动画，其他应用的进度分别显示在队列卡片。
                                val resolvedCurrentApp = when {
                                    primaryMainApp != null -> primaryMainApp
                                    prevActive.currentApp != null &&
                                        prevActive.currentApp.appKey in progressSnapshot.activeFastTrackKeys -> prevActive.currentApp
                                    latestApp != null && latestApp.appKey in progressSnapshot.activeKeys -> latestApp
                                    else -> prevActive.currentApp
                                }
                                val resolvedChunkIndex = when {
                                    primaryMainApp != null -> primaryMainState?.chunkIndex ?: prevActive.chunkIndex
                                    else -> prevActive.chunkIndex
                                }
                                val resolvedStage = when {
                                    primaryMainApp != null -> primaryMainState?.stage ?: BackupStage.SLICING
                                    latestState != null -> latestState.stage
                                    else -> prevActive.stage
                                }
                                val resolvedSpeed = when {
                                    progressSnapshot.totalSpeedBytesPerSec > 0L -> progressSnapshot.totalSpeedBytesPerSec
                                    primaryMainState != null && primaryMainState.speedBytesPerSec > 0L -> primaryMainState.speedBytesPerSec
                                    latestState != null && latestState.speedBytesPerSec > 0L -> latestState.speedBytesPerSec
                                    else -> prevActive.speedBytesPerSec
                                }
                                val mergedStatus = if (cancellingNow) {
                                    "正在安全取消并清理临时文件..."
                                } else if (activeCount > 1) {
                                    "正在同时备份 $activeCount 个应用 · 已完成 $finishedCount/$totalItemsCount"
                                } else {
                                    val candidateMsg = primaryMainState?.statusMessage?.takeIf { it.isNotBlank() }
                                        ?: latestState?.statusMessage?.takeIf { it.isNotBlank() }
                                        ?: prevActive.statusMessage
                                    candidateMsg.ifBlank { "正在打包…" }
                                }
                                state.copy(
                                    activeBackup = prevActive.copy(
                                        isRunning = true,
                                        currentApp = resolvedCurrentApp,
                                        currentIndex = (finishedCount + activeCount)
                                            .coerceIn(1, totalItemsCount),
                                        totalApps = totalItemsCount,
                                        stage = resolvedStage,
                                        chunkIndex = resolvedChunkIndex,
                                        progressFraction = primaryMainState?.progressFraction
                                            ?: latestState?.progressFraction
                                            ?: prevActive.progressFraction,
                                        batchProgressFraction = maxOf(
                                            prevActive.batchProgressFraction,
                                            maxOf(currentBatchProgressFraction(), appsWeightedFraction.coerceIn(0f, 1f))
                                        ),
                                        bytesProcessed = maxOf(prevActive.bytesProcessed, batchProcessedNow),
                                        totalBytes = maxOf(prevActive.totalBytes, batchTotalNow),
                                        speedBytesPerSec = resolvedSpeed,
                                        completedPackages = completedSnapshot,
                                        failedPackages = failedSnapshot,
                                        statusMessage = mergedStatus,
                                        activeFractions = progressSnapshot.fractions,
                                        extendedVisualFrames = prevActive.extendedVisualFrames
                                    ),
                                    activeBackupMainKey = progressSnapshot.activeMainTrackKey,
                                    activeBackupFastTrackKeys = progressSnapshot.activeFastTrackKeys
                                )
                            }
                        },
                        onItemFinished = { app, _, outcome ->
                            val key = app.appKey
                            when {
                                outcome.cancelled -> cancelled.set(true)
                                outcome.record != null -> {
                                    inProgressFractions.remove(key)
                                    completed.add(key)
                                    val hadPriorFailure = failed.remove(key) != null ||
                                        transientFailures.remove(sessionId to key) != null
                                    processedBytes.addAndGet(outcome.sourceBytesProcessed.coerceAtLeast(0L))
                                    compressedBytes.addAndGet(outcome.record.archiveSizeBytes.coerceAtLeast(0L))
                                    // 仅在同批次存在历史失败记录时才写盘移除，避免每个小 APK 完成都触发同步 JSON 读写与全量 pruneMissing 扫描。
                                    if (hadPriorFailure) {
                                        val remainingFailures = runCatching { failureStore.remove(sessionId, key) }
                                            .getOrElse { error ->
                                                if (error is CancellationException) throw error
                                                _uiState.value.backupFailures
                                            }
                                        updateFailureState(mergeTransientFailures(remainingFailures))
                                    }
                                    syncBatchProgress()
                                }
                                else -> recordFailure(
                                    appKey = key,
                                    packageName = app.packageName,
                                    appName = app.appName,
                                    userId = app.userId,
                                    userLabel = app.userLabel,
                                    reason = outcome.error ?: "未知错误"
                                )
                            }
                        },
                        taskRunner = { app, index, _, onItemProgress ->
                            val key = app.appKey
                            inProgressFractions[key] = 0f
                            pipelineRepository.backupSingleApp(
                                app = app,
                                index = index,
                                totalApps = totalItemsCount,
                                settings = settings,
                                effectivePassphrase = effectivePassphrase,
                                cancelFlagFile = cancelFlag,
                                completedPackages = completed.toSet(),
                                failedPackages = failed.toMap(),
                                sessionId = sessionId,
                                sessionLabel = sessionLabel,
                                scope = resolvedScopes[key] ?: AppBackupScope(),
                                onStateUpdate = onItemProgress
                            )
                        }
                    )
                    if (dualTrackResult.cancelled || isCancelRequested()) {
                        cancelled.set(true)
                    }
                    val terminalItems = completed.size + failed.size
                    _uiState.update { state ->
                        state.copy(
                            activeBackup = state.activeBackup.copy(
                                currentIndex = terminalItems.coerceAtMost(totalItemsCount),
                                completedPackages = completed.toSet(),
                                activeFractions = emptyMap(),
                                failedPackages = failed.toMap(),
                                batchProgressFraction = maxOf(
                                    state.activeBackup.batchProgressFraction,
                                    currentBatchProgressFraction()
                                ),
                                statusMessage = "已处理 $terminalItems/$totalItemsCount 项"
                            ),
                            activeBackupMainKey = null,
                            activeBackupFastTrackKeys = emptySet()
                        )
                    }
                    updateArchivesState(
                        records = catalogStore.loadRecords(pruneMissing = true),
                        failures = mergeTransientFailures(failureStore.loadRecords())
                    )
                }

                // 扩展个人数据项保持串行执行，并归入当前批次的失败分组。
                if (!isCancelRequested()) {
                    for ((extIndex, extType) in selectedExtended.withIndex()) {
                        if (isCancelRequested()) {
                            cancelled.set(true)
                            break
                        }
                        val key = ExtendedAnimationVisualProvider.extendedStageKey(extType)
                        inProgressFractions[key] = 0f
                        // 优先采用实时采样到的首帧真实 4×4 色阵，否则回落至该扩展数据类型的专属默认色阵。
                        val resolvedGrid = sampledExtendedFrames[key]
                            ?.firstOrNull()
                            ?.pixelGrid
                            ?.takeIf { it.size == 16 }
                            ?: ExtendedAnimationVisualProvider.defaultPixelGrid(extType)
                        val outcome = pipelineRepository.backupExtendedDataItem(
                            type = extType,
                            index = enrichedApps.size + extIndex + 1,
                            totalItems = totalItemsCount,
                            settings = settings,
                            effectivePassphrase = effectivePassphrase,
                            cancelFlagFile = cancelFlag,
                            completedKeys = completed.toSet(),
                            failedKeys = failed.toMap(),
                            sessionId = sessionId,
                            sessionLabel = sessionLabel,
                            iconPixelGrid = resolvedGrid,
                            onStateUpdate = { activeState ->
                                val reportedFraction = activeState.progressFraction.coerceIn(0f, 1f)
                                inProgressFractions.compute(key) { _, previous ->
                                    maxOf(previous ?: 0f, reportedFraction)
                                }
                                val cancellingNow = isCancelRequested()
                                _uiState.update {
                                    it.copy(
                                        activeBackup = activeState.copy(
                                            activeFractions = mapOf(key to (inProgressFractions[key] ?: reportedFraction)),
                                            batchProgressFraction = maxOf(
                                                it.activeBackup.batchProgressFraction,
                                                currentBatchProgressFraction()
                                            ),
                                            completedPackages = completed.toSet(),
                                            failedPackages = failed.toMap(),
                                            statusMessage = if (cancellingNow) {
                                                "正在安全取消并清理临时文件..."
                                            } else {
                                                activeState.statusMessage
                                            },
                                            extendedVisualFrames = it.activeBackup.extendedVisualFrames
                                        )
                                    )
                                }
                            }
                        )
                        when {
                            outcome.cancelled -> {
                                cancelled.set(true)
                                break
                            }
                            outcome.record != null -> {
                                inProgressFractions.remove(key)
                                completed.add(key)
                                failed.remove(key)
                                processedBytes.addAndGet(outcome.sourceBytesProcessed.coerceAtLeast(0L))
                                compressedBytes.addAndGet(outcome.record.archiveSizeBytes.coerceAtLeast(0L))
                                transientFailures.remove(sessionId to key)
                                val remainingFailures = runCatching { failureStore.remove(sessionId, key) }
                                    .getOrElse { error ->
                                        if (error is CancellationException) throw error
                                        _uiState.value.backupFailures
                                    }
                                updateFailureState(mergeTransientFailures(remainingFailures))
                                syncBatchProgress()
                            }
                            else -> recordFailure(
                                appKey = key,
                                packageName = "io.cratebackup.extended.${extType.name.lowercase()}",
                                appName = extType.label,
                                userId = 0,
                                userLabel = "设备数据",
                                reason = outcome.error ?: "未知错误"
                            )
                        }
                        updateArchivesState(
                            catalogStore.loadRecords(pruneMissing = true),
                            mergeTransientFailures(failureStore.loadRecords())
                        )
                    }
                }

                val elapsedSec = ((System.currentTimeMillis() - batchStartMs).coerceAtLeast(1L)) / 1000.0
                val processed = processedBytes.get()
                val terminalState = buildBatchTerminalState(
                    totalApps = totalItemsCount,
                    completedPackages = completed.toSet(),
                    failedPackages = failed.toMap(),
                    cancelled = isCancelRequested(),
                    batchProcessedBytes = processed,
                    batchTotalBytes = maxOf(processed, currentBatchEstimatedTotalBytes()),
                    batchCompressedBytes = compressedBytes.get(),
                    avgSpeedBytesPerSec = if (processed > 0L) (processed / elapsedSec).toLong() else 0L,
                    fallbackState = _uiState.value.activeBackup,
                    itemUnit = if (selectedExtended.isEmpty()) "应用" else "项"
                )
                updateArchivesState(
                    catalogStore.loadRecords(pruneMissing = true),
                    mergeTransientFailures(failureStore.loadRecords())
                )
                _uiState.update { state ->
                    state.copy(
                        activeBackup = terminalState,
                        activeBackupMainKey = null,
                        activeBackupFastTrackKeys = emptySet(),
                        toastMessage = terminalState.statusMessage
                    )
                }
                terminalStateWritten = true
                CrateBackupWidgetProvider.requestUpdate(getApplication())
            } catch (cancel: CancellationException) {
                cancelled.set(true)
                throw cancel
            } catch (error: Exception) {
                val reason = error.message ?: "备份任务意外中断"
                val (records, storedFailures) = withContext(NonCancellable + Dispatchers.IO) {
                    val latestRecords = runCatching { catalogStore.loadRecords(pruneMissing = true) }.getOrNull()
                    val latestFailures = runCatching { failureStore.loadRecords() }.getOrNull()
                    latestRecords to latestFailures
                }
                if (records != null) {
                    updateArchivesState(
                        records,
                        mergeTransientFailures(storedFailures ?: _uiState.value.backupFailures)
                    )
                } else if (storedFailures != null) {
                    updateFailureState(mergeTransientFailures(storedFailures))
                }
                _uiState.update { state ->
                    state.copy(
                        activeBackup = state.activeBackup.copy(
                            isRunning = false,
                            stage = BackupStage.FAILED,
                            completedPackages = completed.toSet(),
                            failedPackages = failed.toMap(),
                            statusMessage = "备份任务中断：$reason",
                            extendedVisualFrames = emptyMap()
                        ),
                        activeBackupMainKey = null,
                        activeBackupFastTrackKeys = emptySet(),
                        toastMessage = "备份任务中断：$reason"
                    )
                }
                terminalStateWritten = true
            } finally {
                mediaThumbSamplingJob?.cancel()
                extendedEstimateJob?.cancel()
                sampledExtendedFrames.clear()
                val wasCancelled = isCancelRequested()
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) { cancelFlag.delete() }
                    if (currentCancelFlagFile == cancelFlag) {
                        currentCancelFlagFile = null
                    }
                    if (currentBackupCancelRequested === cancelRequested) {
                        currentBackupCancelRequested = null
                    }
                    if (!terminalStateWritten) {
                        _uiState.update { state ->
                            if (!state.activeBackup.isRunning) state else state.copy(
                                activeBackup = state.activeBackup.copy(
                                    isRunning = false,
                                    stage = if (wasCancelled) BackupStage.CANCELLED else BackupStage.FAILED,
                                    statusMessage = if (wasCancelled) "备份已取消" else "备份任务未完成",
                                    extendedVisualFrames = emptyMap()
                                ),
                                activeBackupMainKey = null,
                                activeBackupFastTrackKeys = emptySet()
                            )
                        }
                    }
                    sendTerminalNotificationOnce()
                }
            }
        }
        backupJob?.invokeOnCompletion { cause ->
            if (!finishNotificationSent.get()) {
                val wasCancelled = cause is CancellationException || cancelRequested.get() || cancelFlag.exists()
                _uiState.update { state ->
                    if (!state.activeBackup.isRunning) state else state.copy(
                        activeBackup = state.activeBackup.copy(
                            isRunning = false,
                            stage = if (wasCancelled) BackupStage.CANCELLED else BackupStage.FAILED,
                            statusMessage = if (wasCancelled) "备份已取消" else "备份任务未能完成"
                        ),
                        activeBackupMainKey = null,
                        activeBackupFastTrackKeys = emptySet(),
                        toastMessage = if (wasCancelled) "备份已取消" else "备份任务未能完成"
                    )
                }
                runCatching { cancelFlag.delete() }
                if (currentCancelFlagFile == cancelFlag) currentCancelFlagFile = null
                if (currentBackupCancelRequested === cancelRequested) currentBackupCancelRequested = null
                sendTerminalNotificationOnce()
            }
        }
    }

    /**
     * 触发当前批量备份任务的协作式取消：
     * 1. 立即同步置位内存原子取消标记，防止异步写盘窗口内调度器继续领取新任务或覆盖取消文案；
     * 2. 在 `Dispatchers.IO` 写入取消标志文件以中止 Rust 底层打包循环与 Root 子进程并清理临时文件。
     */
    fun cancelBackup() {
        val flagFile = currentCancelFlagFile ?: return
        currentBackupCancelRequested?.set(true)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                flagFile.parentFile?.mkdirs()
                flagFile.writeText("cancel", Charsets.UTF_8)
            }
        }
        _uiState.update { state ->
            if (!state.activeBackup.isRunning) {
                state
            } else {
                state.copy(
                    activeBackup = state.activeBackup.copy(
                        statusMessage = "正在安全取消并清理临时文件..."
                    )
                )
            }
        }
    }

    /**
     * 对纸箱仓库中的单条归档执行 BLAKE3 完整性校验（含可选加密校验）。
     *
     * @param archive 待校验的归档记录。
     * @param passphrase 可选解密口令（严禁输出到日志）。
     */
    fun verifyArchive(archive: ArchiveRecord, passphrase: String? = null) {
        startVerification(listOf(archive), passphrase)
    }

    /**
     * 为指定批次启动 BLAKE3 完整性校验任务，实时驱动 2.5D X 光质检舞台 [VerifyUiState] 与兼容摘要状态。
     *
     * 启动时立即将 [CrateBackupUiState.verifyState] 置为 [VerifyStage.SCANNING] 并预填待检列表，
     * 在受限的 IO 协程中并行校验（向仓库命名传入 `persistResult = false`），由 [VerifyResultBatchPersister]
     * 按有界批次与定时窗口一次持锁合并写回归档索引，显著减少大仓库逐条重写整份 JSON 的开销。
     * 结束、取消或异常时均在非取消上下文中安全提交已完成结果并清除内存与磁盘中的 `VERIFYING` 残留，
     * 写入失败如实向用户提示，绝不吞掉 [CancellationException]。
     *
     * @param records 本批次待校验的归档记录列表，按归档标识去重。
     * @param passphrase 可选解密口令（严禁输出到日志）。
     */
    private fun startVerification(records: List<ArchiveRecord>, passphrase: String?) {
        if (records.isEmpty() || verificationJob?.isCompleted == false) return
        val archives = records.distinctBy { it.id }
        val effectivePassphrase = passphrase?.takeIf { it.isNotEmpty() }
            ?: _uiState.value.settings.defaultPassphrase.takeIf { it.isNotEmpty() }
        val verificationSettings = _uiState.value.settings
        val totalBytes = archives.sumOf { it.archiveSizeBytes.coerceAtLeast(1L) }.coerceAtLeast(1L)
        val targetArchiveIds = archives.mapTo(HashSet()) { it.id }
        // 记录校验前状态（历史残留的 VERIFYING 规范化为 UNKNOWN），用于取消、异常或写盘失败时恢复界面状态。
        val preVerifyStates = archives.associate { record ->
            record.id to if (record.verifiedState == VerifyState.VERIFYING) {
                VerifyState.UNKNOWN
            } else {
                record.verifiedState
            }
        }
        val staleDiskVerifyingIds = archives
            .filter { it.verifiedState == VerifyState.VERIFYING }
            .mapTo(HashSet()) { it.id }

        _uiState.update { state ->
            val markedArchives = state.archives.map { record ->
                if (record.id in targetArchiveIds) record.copy(verifiedState = VerifyState.VERIFYING) else record
            }
            state.copy(
                archives = markedArchives,
                backupSessions = groupArchivesIntoSessions(markedArchives, state.backupFailures),
                verification = VerificationUiState(
                    isRunning = true,
                    dialogVisible = false,
                    totalCount = archives.size,
                    statusMessage = "准备校验归档…"
                ),
                verifyState = VerifyUiState(
                    stage = VerifyStage.SCANNING,
                    isRunning = true,
                    targetArchives = archives,
                    currentArchive = archives.firstOrNull(),
                    currentIndex = 1,
                    totalCount = archives.size,
                    progressFraction = 0f,
                    message = "准备校验归档…",
                    passedIds = emptySet(),
                    corruptedIds = emptyMap(),
                    bytesVerified = 0L,
                    totalBytes = totalBytes,
                    isEngineFinished = false,
                    persistWarning = null,
                    dependencyWarningCount = 0
                )
            )
        }

        verificationJob = viewModelScope.launch {
            var validCount = 0
            var invalidCount = 0
            var damagedCount = 0
            var completedCount = 0
            val passedIds = LinkedHashSet<String>()
            val corruptedIds = LinkedHashMap<String, String>()
            val issues = LinkedHashMap<String, VerifyIssue>()
            val completedStates = ConcurrentHashMap<String, VerifyState>()
            val batchPersister = VerifyResultBatchPersister(
                persistBatch = catalogStore::updateVerifyStates
            )
            val lock = Any()
            val active = linkedMapOf<String, ArchiveRecord>()
            val fractions = linkedMapOf<String, Float>()
            var completedWeight = 0L
            var lastEmit = 0L
            var sampleTime = System.nanoTime()
            var sampleBytes = 0L
            var bytesRead = 0L
            var speed = 0L

            /**
             * 在持锁状态下提取通过、未通过及问题分类的线程安全快照，供终态界面发布使用。
             */
            fun snapshotOutcomeSets(): Triple<Set<String>, Map<String, String>, Map<String, VerifyIssue>> =
                synchronized(lock) {
                    Triple(passedIds.toSet(), corruptedIds.toMap(), issues.toMap())
                }

            /**
             * 在校验完成、取消或异常收尾时安全提交已完成结果并刷新最新索引。
             *
             * 优先在 [NonCancellable] 上下文中将待写缓冲区及历史残留的 `VERIFYING` 清理状态一次性落盘，
             * 再重读最新磁盘记录以保留并发期间的其他元数据改动；若磁盘读写失败则回退到内存收敛，
             * 确保任何归档都不会滞留在 [VerifyState.VERIFYING]，并将失败异常如实返回上层提示。
             *
             * @return 收敛后的归档列表与可选持久化错误（无错误时为 `null`）。
             */
            suspend fun finalizeVerificationPersistence(): Pair<List<ArchiveRecord>, Throwable?> {
                val cleanupStates = staleDiskVerifyingIds
                    // 显式按归档 ID 查键，避免将已完成的校验结果重置为未知。
                    .filterNot { completedStates.containsKey(it) }
                    .associateWith { VerifyState.UNKNOWN }
                val flushResult = batchPersister.finishAndFlushAll(cleanupStates)
                val persistError = flushResult.error ?: batchPersister.currentError()
                val latestDisk = runCatching {
                    withContext(NonCancellable) {
                        catalogStore.loadRecords(pruneMissing = true)
                    }
                }.getOrElse { loadError ->
                    val fallback = _uiState.value.archives.map { record ->
                        if (record.id !in targetArchiveIds) {
                            record
                        } else {
                            val resolved = completedStates[record.id]
                                ?: preVerifyStates[record.id]
                                ?: VerifyState.UNKNOWN
                            record.copy(verifiedState = resolved)
                        }
                    }
                    return fallback to (persistError ?: loadError)
                }
                val reconciled = latestDisk.map { record ->
                    if (record.id !in targetArchiveIds) {
                        record
                    } else {
                        val resolved = completedStates[record.id]
                            ?: record.verifiedState.takeUnless { it == VerifyState.VERIFYING }
                            ?: preVerifyStates[record.id]
                            ?: VerifyState.UNKNOWN
                        if (record.verifiedState == resolved) record else record.copy(verifiedState = resolved)
                    }
                }
                return reconciled to persistError
            }

            /**
             * 调用者持有批次锁，合并工作线程上报的进度，仅在任务终态复制结果集。
             * 原生回调中的 CDC 字节是逻辑量，整体进度仍以每个归档在批次中的权重计算。
             *
             * @param boundary 任务开始和结束时立即刷新，中间帧合并至约每秒二十次。
             * @param finished 有新结果时更新通过与未通过集合，无文件访问。
             */
            fun publish(boundary: Boolean, finished: Boolean = false) {
                if (!isActive) return
                val now = System.nanoTime()
                if (!boundary && now - lastEmit < 50_000_000L) return
                lastEmit = now
                val elapsed = now - sampleTime
                if (elapsed >= 500_000_000L) {
                    speed = ((bytesRead - sampleBytes) * 1e9 / elapsed).toLong()
                    sampleTime = now
                    sampleBytes = bytesRead
                }
                val current = active.values.firstOrNull()
                val inFlight = active.values.sumOf { item ->
                    (item.archiveSizeBytes.coerceAtLeast(1L) * fractions.getValue(item.id).toDouble()).toLong()
                }
                val verified = (completedWeight + inFlight).coerceAtMost(totalBytes)
                val progress = if (completedCount == archives.size) 1f else
                    (verified.toDouble() / totalBytes).toFloat().coerceIn(0f, 0.9999f)
                val message = "已校验 $completedCount/${archives.size} · 并发 ${active.size} · 剩余 ${archives.size - completedCount}"
                val snapshot = fractions.toMap()
                _uiState.update { state ->
                    state.copy(
                        verification = state.verification.copy(
                            currentAppName = current?.appName.orEmpty(),
                            completedCount = completedCount,
                            progressFraction = progress,
                            validCount = validCount,
                            invalidCount = invalidCount,
                            statusMessage = message
                        ),
                        verifyState = state.verifyState.copy(
                            currentArchive = current,
                            currentIndex = (completedCount + active.size).coerceAtMost(archives.size),
                            activeFractions = snapshot,
                            speedBytesPerSec = if (current == null) 0L else speed,
                            progressFraction = progress,
                            passedIds = if (finished) passedIds.toSet() else state.verifyState.passedIds,
                            corruptedIds = if (finished) corruptedIds.toMap() else state.verifyState.corruptedIds,
                            issues = if (finished) issues.toMap() else state.verifyState.issues,
                            bytesVerified = verified,
                            message = message
                        )
                    )
                }
            }

            try {
                batchPersister.startPeriodicFlush(this)
                BatchConcurrency(getApplication<Application>(), verificationSettings, verifying = true).execute(
                    items = archives,
                    key = { it.id },
                    // 快照 JSON 的体积无法代表引用的数据块总量，按未知大小控制磁盘争用。
                    bytes = { if (it.isCdcSnapshot) 0L else it.archiveSizeBytes }
                ) { archive ->
                    var previousBytes = 0L
                    synchronized(lock) {
                        active[archive.id] = archive
                        fractions[archive.id] = 0f
                        publish(boundary = true)
                    }
                    val outcome = try {
                        pipelineRepository.verifyArchive(
                            archive = archive,
                            passphrase = effectivePassphrase,
                            settings = verificationSettings,
                            persistResult = false
                        ) { bytes, total ->
                            synchronized(lock) {
                                if (archive.id in active) {
                                    val ratio = (bytes.toDouble() / total.coerceAtLeast(1L)).toFloat().coerceIn(0f, 1f)
                                    fractions[archive.id] = maxOf(fractions.getValue(archive.id), ratio)
                                    bytesRead += (bytes - previousBytes).coerceAtLeast(0L)
                                    previousBytes = maxOf(previousBytes, bytes)
                                    publish(boundary = false)
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        BackupPipelineRepository.verificationOutcome(null, archive.isCdcSnapshot)
                    }
                    completedStates[archive.id] = outcome.verifyState
                    synchronized(lock) {
                        active.remove(archive.id)
                        fractions.remove(archive.id)
                        if (outcome.verifyState == VerifyState.VALID) {
                            validCount++
                            passedIds.add(archive.id)
                        } else {
                            invalidCount++
                            if (outcome.verifyState == VerifyState.CORRUPTED) damagedCount++
                            corruptedIds[archive.id] = outcome.message
                            issues[archive.id] = outcome.issue ?: VerifyIssue.UNREADABLE
                        }
                        completedWeight += archive.archiveSizeBytes.coerceAtLeast(1L)
                        completedCount++
                        publish(boundary = true, finished = true)
                    }
                    // 在释放同步锁后入队合并写盘，避免逐条重写整份 JSON 并防止持锁挂起。
                    batchPersister.record(archive.id, outcome.verifyState)
                }
                // 单个工作协程独立取消也可能导致批次正常返回，严禁将缺少结果的归档算作通过。
                if (completedCount != archives.size) throw CancellationException("校验未全部完成")
                val (reconciled, persistError) = finalizeVerificationPersistence()
                val persistWarning = persistError?.let {
                    "校验结果写入归档索引失败，重启后状态可能未保存"
                }
                val (passedSnapshot, corruptedSnapshot, issuesSnapshot) = snapshotOutcomeSets()
                val dependencyById = ArchiveDependencyInspector.inspectAll(reconciled)
                var brokenDepCount = 0
                var unverifiedDepCount = 0
                for (targetId in targetArchiveIds) {
                    val inspection = dependencyById[targetId] ?: continue
                    if (inspection.isDependencyInvalid) {
                        brokenDepCount++
                    } else if (inspection.requiresParentVerification) {
                        unverifiedDepCount++
                    }
                }
                val dependencyWarningCount = brokenDepCount + unverifiedDepCount
                val hasIncrementalTarget = archives.any { it.isIncremental }
                val authFailedCount = corruptedSnapshot.keys.count { issuesSnapshot[it] == VerifyIssue.AUTHENTICATION }
                val unreadableCount = corruptedSnapshot.keys.count { id ->
                    val issue = issuesSnapshot[id]
                    issue == VerifyIssue.UNREADABLE || issue == null
                }
                val baseSummary = if (invalidCount == 0) {
                    when {
                        brokenDepCount > 0 ->
                            "文件校验通过 $validCount 项，但有 $brokenDepCount 个增量归档父链异常，暂无法直接恢复"
                        unverifiedDepCount > 0 ->
                            "本批 $validCount 个文件校验通过；有 $unverifiedDepCount 个增量归档的父链仍待校验"
                        hasIncrementalTarget ->
                            "文件与增量父链校验通过：$validCount 个归档完好"
                        else ->
                            "文件完整性校验通过：$validCount 个归档完好"
                    }
                } else {
                    val reason = corruptedSnapshot.values.firstOrNull().orEmpty()
                    val parts = buildList {
                        add("文件通过 $validCount")
                        if (damagedCount > 0) add("内容损坏 $damagedCount")
                        if (authFailedCount > 0) add("认证失败 $authFailedCount（待校验）")
                        if (unreadableCount > 0) add("读取失败 $unreadableCount（待校验）")
                    }
                    val headline = parts.joinToString("，")
                    if (reason.isNotBlank()) "$headline。$reason" else headline
                }
                val summary = if (persistWarning != null) "$baseSummary（$persistWarning）" else baseSummary
                updateArchivesState(reconciled)
                _uiState.update { state ->
                    state.copy(
                        verification = state.verification.copy(
                            isRunning = false,
                            completedCount = completedCount,
                            progressFraction = 1f,
                            currentAppName = "",
                            statusMessage = summary,
                            validCount = validCount,
                            invalidCount = invalidCount
                        ),
                        verifyState = state.verifyState.copy(
                            stage = VerifyStage.COMPLETED,
                            isRunning = false,
                            currentArchive = null,
                            currentIndex = completedCount,
                            progressFraction = 1f,
                            passedIds = passedSnapshot,
                            corruptedIds = corruptedSnapshot,
                            issues = issuesSnapshot,
                            bytesVerified = totalBytes,
                            message = summary,
                            isEngineFinished = true,
                            persistWarning = persistWarning,
                            dependencyWarningCount = dependencyWarningCount
                        ),
                        toastMessage = summary
                    )
                }
            } catch (error: Exception) {
                val (passedSnapshot, corruptedSnapshot, issuesSnapshot) = snapshotOutcomeSets()
                if (error is CancellationException) {
                    val (reconciled, persistError) = withContext(NonCancellable) {
                        finalizeVerificationPersistence()
                    }
                    val persistWarning = persistError?.let {
                        "已完成的校验结果写入归档索引失败，重启后状态可能未保存"
                    }
                    val cancelMessage = if (persistWarning != null) {
                        "完整性校验已取消（$persistWarning）"
                    } else {
                        "完整性校验已取消"
                    }
                    updateArchivesState(reconciled)
                    _uiState.update { state ->
                        state.copy(
                            verification = state.verification.copy(
                                isRunning = false,
                                statusMessage = cancelMessage
                            ),
                            verifyState = state.verifyState.copy(
                                stage = VerifyStage.CANCELLED,
                                isRunning = false,
                                currentArchive = null,
                                activeFractions = emptyMap(),
                                speedBytesPerSec = 0L,
                                passedIds = passedSnapshot,
                                corruptedIds = corruptedSnapshot,
                                issues = issuesSnapshot,
                                message = cancelMessage,
                                isEngineFinished = true,
                                persistWarning = persistWarning
                            ),
                            toastMessage = persistWarning ?: state.toastMessage
                        )
                    }
                    throw error
                }
                val (reconciled, persistError) = withContext(NonCancellable) {
                    finalizeVerificationPersistence()
                }
                val persistWarning = persistError?.let {
                    "已完成的校验结果写入归档索引失败，请检查存储空间与权限"
                }
                val summary = if (persistWarning != null) {
                    "完整性校验未能完成（$persistWarning）"
                } else {
                    "完整性校验未能完成，请检查备份目录与归档索引"
                }
                updateArchivesState(reconciled)
                _uiState.update { state ->
                    state.copy(
                        verification = state.verification.copy(
                            isRunning = false,
                            currentAppName = "",
                            statusMessage = summary,
                            validCount = validCount,
                            invalidCount = invalidCount
                        ),
                        verifyState = state.verifyState.copy(
                            stage = VerifyStage.COMPLETED,
                            isRunning = false,
                            currentArchive = null,
                            activeFractions = emptyMap(),
                            speedBytesPerSec = 0L,
                            passedIds = passedSnapshot,
                            corruptedIds = corruptedSnapshot,
                            issues = issuesSnapshot,
                            message = summary,
                            isEngineFinished = true,
                            persistWarning = persistWarning
                        ),
                        toastMessage = summary
                    )
                }
            }
        }
    }

    /**
     * 请求取消，保留作业引用直至所有子任务关闭文件、撤销进度并刷新索引。
     * 主线程不等待原生读取，终态由校验协程统一发布。
     */
    fun cancelVerification() {
        val job = verificationJob?.takeIf { it.isActive } ?: return
        _uiState.update { state ->
            state.copy(
                verification = state.verification.copy(dialogVisible = false, statusMessage = "正在取消校验…"),
                verifyState = state.verifyState.copy(message = "正在取消校验…")
            )
        }
        job.cancel()
    }

    /**
     * 隐藏完整性校验进度与结果弹窗（后台校验任务仍可继续运行）。
     */
    fun hideVerificationDialog() {
        _uiState.update { it.copy(verification = it.verification.copy(dialogVisible = false)) }
    }

    /**
     * 展示完整性校验进度与结果弹窗。
     */
    fun showVerificationDialog() {
        _uiState.update { it.copy(verification = it.verification.copy(dialogVisible = true)) }
    }

    /**
     * 打开指定的备份批次准备进入三步式专项恢复向导，重置恢复范围为 [RestoreScope.ALL] 并默认全选该批次归档。
     *
     * @param sessionId 目标备份批次 ID。
     */
    fun openRestoreSession(sessionId: String) {
        _uiState.update { state ->
            val session = state.backupSessions.firstOrNull { it.sessionId == sessionId }
            val defaultSelected = session?.archives?.mapTo(LinkedHashSet()) { it.id } ?: emptySet()
            state.copy(
                activeRestoreSessionId = sessionId,
                activeRestoreScope = RestoreScope.ALL,
                selectedRestoreIds = defaultSelected
            )
        }
    }

    /**
     * 在三步式专项恢复向导第 2 步选定恢复范围，并自动按所选范围预选该批次下对应的归档 ID 集合。
     *
     * @param scope 用户选定的恢复范围（全部 / 仅应用 / 仅相册照片与视频 / 仅其他扩展数据）。
     */
    fun selectRestoreScope(scope: RestoreScope) {
        if (_uiState.value.restoreState.isRunning) return
        _uiState.update { state ->
            val session = state.backupSessions.firstOrNull { it.sessionId == state.activeRestoreSessionId }
            val scopedIds = session?.archives
                ?.filterByRestoreScope(scope)
                ?.mapTo(LinkedHashSet()) { it.id }
                ?: emptySet()
            state.copy(
                activeRestoreScope = scope,
                selectedRestoreIds = scopedIds
            )
        }
    }

    /**
     * 批量覆写当前还原批次的勾选归档集合（用于第 3 步按范围全选或进入页自动预选），自动过滤不属于当前批次的 ID。
     *
     * @param archiveIds 目标勾选的归档 ID 集合。
     */
    fun applyRestoreSelection(archiveIds: Set<String>) {
        if (_uiState.value.restoreState.isRunning) return
        _uiState.update { state ->
            val session = state.backupSessions.firstOrNull { it.sessionId == state.activeRestoreSessionId }
            val validIds = session?.archives?.mapTo(HashSet()) { it.id } ?: emptySet()
            state.copy(selectedRestoreIds = archiveIds.intersect(validIds))
        }
    }

    /**
     * 切换当前还原批次中单个归档的选中状态；批量还原运行期间禁止修改勾选集合。
     *
     * @param archiveId 目标归档 ID。
     */
    fun toggleRestoreSelection(archiveId: String) {
        if (_uiState.value.restoreState.isRunning) return
        _uiState.update { state ->
            val updated = state.selectedRestoreIds.toMutableSet()
            if (!updated.add(archiveId)) {
                updated.remove(archiveId)
            }
            state.copy(selectedRestoreIds = updated)
        }
    }

    /**
     * 全选当前已打开还原批次中的全部归档。
     */
    fun selectAllRestoreInSession() {
        if (_uiState.value.restoreState.isRunning) return
        _uiState.update { state ->
            val session = state.backupSessions.firstOrNull { it.sessionId == state.activeRestoreSessionId }
            val allIds = session?.archives?.mapTo(LinkedHashSet()) { it.id } ?: emptySet()
            state.copy(selectedRestoreIds = allIds)
        }
    }

    /**
     * 清空当前还原批次中已勾选的归档。
     */
    fun clearRestoreSelection() {
        if (_uiState.value.restoreState.isRunning) return
        _uiState.update { it.copy(selectedRestoreIds = emptySet()) }
    }

    /**
     * 启动当前还原批次内已勾选归档的满速批量还原任务。
     *
     * 按顺序解包并执行 Root 还原，实时推送当前归档及完成情况，
     * `failedIds`、`bytesRestored`、`totalBytes`。SMS 归档要求调用方已通过系统默认短信应用角色确认，服务在 IO 协程中写入 Provider，
     * 并将短信恢复结果并入最终状态；全部结束后标记 `isEngineFinished = true` 以供前端决定是否跳过追赶动画。
     *
     * @param passphraseOverride 可选本次临时覆盖解密口令（为空时回落设置中的默认口令；严禁记录日志）。
     * @param fileRestoreTarget 本批次文件归档另选的 SAF 目录，留空时尝试原目录。
     */
    fun startBatchRestore(passphraseOverride: String? = null, fileRestoreTarget: Uri? = null) {
        val snapshot = _uiState.value
        if (snapshot.restoreState.isRunning || snapshot.restoreState.stage == RestoreStage.RESTORING) return

        val session = snapshot.backupSessions.firstOrNull { it.sessionId == snapshot.activeRestoreSessionId }
        val targetArchives = session?.archives?.filter { it.id in snapshot.selectedRestoreIds }.orEmpty()
        if (targetArchives.isEmpty()) {
            _uiState.update { it.copy(toastMessage = "请先选择至少一个待还原的归档") }
            return
        }

        val effectivePassphrase = passphraseOverride?.takeIf { it.isNotEmpty() }
            ?: snapshot.settings.defaultPassphrase.takeIf { it.isNotEmpty() }

        if (targetArchives.any { it.encrypted } && effectivePassphrase.isNullOrEmpty()) {
            _uiState.update { it.copy(toastMessage = "所选归档包含加密纸箱，请输入解密口令后再恢复") }
            return
        }

        val activeMode = BackupMode.ROOT
        if (!snapshot.rootAvailable) {
            _uiState.update { it.copy(toastMessage = "当前未检测到 Root 权限，无法执行 Root 批量还原") }
            return
        }

        val cancelDir = File(getApplication<Application>().cacheDir, "cratebackup_cancel").apply {
            if (!exists()) mkdirs()
        }
        val cancelFlag = File(cancelDir, "restore_batch_cancel_${System.currentTimeMillis()}.flag")
        currentRestoreCancelFlagFile = cancelFlag

        val totalBytes = targetArchives.sumOf { it.archiveSizeBytes.coerceAtLeast(0L) }
        val totalCount = targetArchives.size
        val showMediaThumbs = snapshot.settings.showMediaThumbnailsInAnimation
        // 解包前先为所有扩展数据归档预填专属 4×4 色阵（优先使用归档记录已保存的色阵，否则回落专属默认配色）。
        val initialRestoreFrames = targetArchives
            .filter { it.isExtendedData && it.extendedDataType != null }
            .associate { archive ->
                val extType = archive.extendedDataType!!
                val spec = ExtendedAnimationVisualProvider.visualSpec(extType)
                val grid = archive.iconPixelGrid.takeIf { it.size == 16 } ?: spec.defaultPixelGrid
                archive.id to listOf(
                    ExtendedVisualFrame(
                        pixelGrid = grid,
                        blurredBitmap = null,
                        isVideo = spec.isVideo,
                        sourceLabel = spec.badgeLabel
                    )
                )
            }

        // 同步置位运行态，防止双击在协程启动前触发并发批量还原。
        _uiState.update { state ->
            state.copy(
                restoreState = RestoreUiState(
                    stage = RestoreStage.RESTORING,
                    isRunning = true,
                    targetArchiveId = targetArchives.firstOrNull()?.id,
                    currentArchive = targetArchives.firstOrNull(),
                    currentIndex = 1,
                    totalCount = totalCount,
                    progressFraction = 0f,
                    message = "正在准备批量还原（共 $totalCount 项）...",
                    bytesRestored = 0L,
                    totalBytes = totalBytes,
                    isEngineFinished = false,
                    extendedVisualFrames = initialRestoreFrames
                )
            )
        }

        batchRestoreJob = viewModelScope.launch {
            val completedIds = LinkedHashSet<String>()
            val failedIds = LinkedHashMap<String, String>()
            val fileRestoreMessages = ArrayList<String>()
            val smsRestoreMessages = ArrayList<String>()
            val liveRestoreFrames = ConcurrentHashMap<String, List<ExtendedVisualFrame>>(initialRestoreFrames)
            var bytesRestored = 0L
            var cancelled = false

            try {
                if (!checkRestorePermission()) return@launch
                for ((idx, archive) in targetArchives.withIndex()) {
                    if (cancelFlag.exists()) {
                        cancelled = true
                        break
                    }

                    _uiState.update { state ->
                        state.copy(
                            restoreState = RestoreUiState(
                                stage = RestoreStage.RESTORING,
                                isRunning = true,
                                targetArchiveId = archive.id,
                                currentArchive = archive,
                                currentIndex = idx + 1,
                                totalCount = totalCount,
                                progressFraction = idx.toFloat() / totalCount.toFloat(),
                                message = "正在拆箱恢复 ${archive.appName} (${idx + 1}/$totalCount)...",
                                completedIds = completedIds.toSet(),
                                failedIds = failedIds.toMap(),
                                bytesRestored = bytesRestored,
                                totalBytes = totalBytes,
                                isEngineFinished = false,
                                extendedVisualFrames = liveRestoreFrames.toMap()
                            )
                        )
                    }

                    val mediaExtType = archive.extendedDataType?.takeIf {
                        archive.isExtendedData && (
                            it == ExtendedDataType.PHOTOS ||
                                it == ExtendedDataType.VIDEOS ||
                                it == ExtendedDataType.PHOTOS_VIDEOS
                            )
                    }
                    val outcome = pipelineRepository.restoreArchive(
                        archive = archive,
                        activeMode = activeMode,
                        passphrase = effectivePassphrase,
                        externalCancelFlag = cancelFlag,
                        fileRestoreTarget = fileRestoreTarget,
                        onExtendedMediaExtracted = if (showMediaThumbs && mediaExtType != null) {
                            { extractedDir ->
                                // 归档解压出媒体文件后立即在内存中零落盘采样模糊缩略图帧并实时推入解包舞台。
                                val sampledFrames = ExtendedAnimationVisualProvider.sampleExtractedDirectoryFrames(
                                    extractedDir = extractedDir,
                                    type = mediaExtType,
                                    showThumbnails = true
                                )
                                liveRestoreFrames[archive.id] = sampledFrames
                                _uiState.update { state ->
                                    if (!state.restoreState.isRunning) {
                                        state
                                    } else {
                                        state.copy(
                                            restoreState = state.restoreState.copy(
                                                extendedVisualFrames = liveRestoreFrames.toMap()
                                            )
                                        )
                                    }
                                }
                            }
                        } else {
                            null
                        },
                        onProgress = { itemProgress, msg ->
                            val overall = ((idx + itemProgress.coerceIn(0f, 1f)) / totalCount.toFloat()).coerceIn(0f, 1f)
                            val approxBytes = (bytesRestored + (archive.archiveSizeBytes * itemProgress).toLong())
                                .coerceAtMost(totalBytes)
                            _uiState.update { state ->
                                state.copy(
                                    restoreState = state.restoreState.copy(
                                        stage = RestoreStage.RESTORING,
                                        isRunning = true,
                                        targetArchiveId = archive.id,
                                        currentArchive = archive,
                                        currentIndex = idx + 1,
                                        totalCount = totalCount,
                                        progressFraction = overall,
                                        message = msg,
                                        bytesRestored = approxBytes,
                                        totalBytes = totalBytes,
                                        isEngineFinished = false,
                                        extendedVisualFrames = liveRestoreFrames.toMap()
                                    )
                                )
                            }
                        }
                    )

                    if (cancelFlag.exists()) {
                        cancelled = true
                        break
                    } else if (outcome.success) {
                        completedIds.add(archive.id)
                        bytesRestored += archive.archiveSizeBytes.coerceAtLeast(0L)
                        if (archive.extendedDataType == ExtendedDataType.FILES && outcome.message.isNotBlank()) {
                            fileRestoreMessages.add(outcome.message)
                        }
                        if (archive.extendedDataType == ExtendedDataType.SMS && outcome.message.isNotBlank()) {
                            smsRestoreMessages.add(outcome.message)
                        }
                    } else {
                        failedIds[archive.id] = outcome.message
                    }
                }

                val finalStage = when {
                    cancelled -> RestoreStage.FAILED
                    completedIds.isEmpty() && failedIds.isNotEmpty() -> RestoreStage.FAILED
                    else -> RestoreStage.SUCCESS
                }
                val fileRestoreSuffix = if (fileRestoreMessages.isNotEmpty()) {
                    " · ${fileRestoreMessages.joinToString("；")}"
                } else {
                    ""
                }
                val smsRestoreSuffix = if (smsRestoreMessages.isNotEmpty()) {
                    " · ${smsRestoreMessages.joinToString("；")}"
                } else {
                    ""
                }
                val finalMessage = when {
                    cancelled -> "已取消批量还原（已完成 ${completedIds.size}/$totalCount）"
                    totalCount == 1 && fileRestoreMessages.size == 1 -> fileRestoreMessages.first()
                    totalCount == 1 && smsRestoreMessages.size == 1 -> smsRestoreMessages.first()
                    failedIds.isEmpty() -> "全部 ${completedIds.size} 项归档已还原完成（${formatByteSize(bytesRestored)}）$fileRestoreSuffix$smsRestoreSuffix"
                    completedIds.isEmpty() -> "批量还原失败：${failedIds.values.firstOrNull() ?: "请检查权限"}"
                    else -> "还原完成 ${completedIds.size} 个，失败 ${failedIds.size} 个$fileRestoreSuffix$smsRestoreSuffix"
                }

                _uiState.update { state ->
                    state.copy(
                        restoreState = RestoreUiState(
                            stage = finalStage,
                            isRunning = false,
                            targetArchiveId = null,
                            currentArchive = null,
                            currentIndex = totalCount,
                            totalCount = totalCount,
                            progressFraction = if (finalStage == RestoreStage.SUCCESS) 1f else state.restoreState.progressFraction,
                            message = finalMessage,
                            completedIds = completedIds.toSet(),
                            failedIds = failedIds.toMap(),
                            bytesRestored = bytesRestored,
                            totalBytes = totalBytes,
                            isEngineFinished = true
                        ),
                        toastMessage = finalMessage
                    )
                }
            } finally {
                liveRestoreFrames.clear()
                withContext(NonCancellable + Dispatchers.IO) {
                    cancelFlag.delete()
                }
                if (currentRestoreCancelFlagFile == cancelFlag) {
                    currentRestoreCancelFlagFile = null
                }
            }
        }
    }

    /**
     * 协作式取消正在进行的批量还原任务。
     */
    fun cancelBatchRestore() {
        val flag = currentRestoreCancelFlagFile ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                flag.parentFile?.mkdirs()
                flag.writeText("cancel", Charsets.UTF_8)
            }
        }
        _uiState.update { state ->
            state.copy(
                restoreState = state.restoreState.copy(
                    message = "正在取消批量还原..."
                )
            )
        }
    }

    /**
     * 对指定备份批次内的所有归档顺序执行 BLAKE3 完整性校验。
     *
     * @param sessionId 目标备份批次 ID。
     * @param passphrase 可选解密口令（严禁输出到日志）。
     */
    fun verifySessionArchives(sessionId: String, passphrase: String? = null) {
        val session = _uiState.value.backupSessions.firstOrNull { it.sessionId == sessionId } ?: return
        startVerification(session.archives, passphrase)
    }

    /**
     * 删除指定备份批次下的所有未锁定归档文件与索引记录；若批次包含已锁定快照则跳过锁定项并提示用户。
     *
     * @param sessionId 待删除的备份批次 ID。
     */
    fun deleteSession(sessionId: String) {
        val session = _uiState.value.backupSessions.firstOrNull { it.sessionId == sessionId } ?: return
        val unlocked = session.archives.filterNot { it.isLocked }
        val lockedCount = session.archives.size - unlocked.size
        if (unlocked.isEmpty() && session.failedApps.isEmpty()) {
            _uiState.update { it.copy(toastMessage = "该批次全部归档均已锁定防误删，请先解锁后再删除") }
            return
        }
        viewModelScope.launch {
            var latest = _uiState.value.archives
            for (archive in unlocked) {
                latest = pipelineRepository.deleteArchive(archive)
            }
            updateArchivesState(latest, failureStore.removeSession(sessionId))
            val retained = unlocked.count { entry -> latest.any { it.id == entry.id } }
            val msg = if (retained > 0 || lockedCount > 0) {
                "已删除 ${unlocked.size - retained} 个，锁定 $lockedCount 个，仍被引用或无法删除 $retained 个"
            } else {
                "已删除备份批次：${session.label}"
            }
            _uiState.update { it.copy(toastMessage = msg) }
        }
    }

    /**
     * 更新单条归档的自定义备注文本。
     *
     * @param archiveId 目标归档 ID。
     * @param note 自定义备注（例如 `"刷机前留档"`）。
     */
    fun updateArchiveNote(archiveId: String, note: String) {
        viewModelScope.launch {
            val updated = catalogStore.updateNote(archiveId, note)
            updateArchivesState(updated)
            _uiState.update { it.copy(toastMessage = "已保存快照备注") }
        }
    }

    /**
     * 切换单条归档的锁定防误删保护状态。
     *
     * @param archiveId 目标归档 ID。
     */
    fun toggleArchiveLock(archiveId: String) {
        viewModelScope.launch {
            val updated = catalogStore.toggleLock(archiveId)
            val isNowLocked = updated.firstOrNull { it.id == archiveId }?.isLocked == true
            updateArchivesState(updated)
            _uiState.update {
                it.copy(toastMessage = if (isNowLocked) "已锁定防误删保护" else "已解除锁定保护")
            }
        }
    }

    /**
     * 通过 Root 还原指定历史归档，保留旧归档的来源标记。
     *
     * @param archive 待还原的归档记录。
     * @param passphrase 可选解密口令（严禁输出到日志）。
     */
    fun restoreArchive(archive: ArchiveRecord, passphrase: String? = null) {
        if (_uiState.value.restoreState.isRunning || _uiState.value.restoreState.stage == RestoreStage.RESTORING) return

        val effectivePassphrase = passphrase?.takeIf { it.isNotEmpty() }
            ?: _uiState.value.settings.defaultPassphrase.takeIf { it.isNotEmpty() }

        if (archive.encrypted && effectivePassphrase.isNullOrEmpty()) {
            _uiState.update { it.copy(toastMessage = "该归档已加密，请输入解密口令后再还原") }
            return
        }

        val activeMode = BackupMode.ROOT
        if (!_uiState.value.rootAvailable) {
            _uiState.update { it.copy(toastMessage = "当前未检测到 Root 权限，无法执行 Root 还原") }
            return
        }

        val showMediaThumbs = _uiState.value.settings.showMediaThumbnailsInAnimation
        val extType = archive.extendedDataType
        val initialFrames = if (archive.isExtendedData && extType != null) {
            val spec = ExtendedAnimationVisualProvider.visualSpec(extType)
            val grid = archive.iconPixelGrid.takeIf { it.size == 16 } ?: spec.defaultPixelGrid
            mapOf(
                archive.id to listOf(
                    ExtendedVisualFrame(
                        pixelGrid = grid,
                        blurredBitmap = null,
                        isVideo = spec.isVideo,
                        sourceLabel = spec.badgeLabel
                    )
                )
            )
        } else {
            emptyMap()
        }

        // 同步置位还原运行态，与 startBatchRestore 共享互斥守卫，防止双击并发启动还原任务。
        _uiState.update {
            it.copy(
                restoreState = RestoreUiState(
                    stage = RestoreStage.RESTORING,
                    isRunning = true,
                    targetArchiveId = archive.id,
                    currentArchive = archive,
                    currentIndex = 1,
                    totalCount = 1,
                    progressFraction = 0.02f,
                    message = "正在准备还原 ${archive.appName} (${archive.userLabel})...",
                    bytesRestored = 0L,
                    totalBytes = archive.archiveSizeBytes,
                    isEngineFinished = false,
                    extendedVisualFrames = initialFrames
                )
            )
        }

        viewModelScope.launch {
            if (!checkRestorePermission()) return@launch
            val mediaExtType = extType?.takeIf {
                archive.isExtendedData && (
                    it == ExtendedDataType.PHOTOS ||
                        it == ExtendedDataType.VIDEOS ||
                        it == ExtendedDataType.PHOTOS_VIDEOS
                    )
            }
            val outcome = pipelineRepository.restoreArchive(
                archive = archive,
                activeMode = activeMode,
                passphrase = effectivePassphrase,
                onExtendedMediaExtracted = if (showMediaThumbs && mediaExtType != null) {
                    { extractedDir ->
                        val sampledFrames = ExtendedAnimationVisualProvider.sampleExtractedDirectoryFrames(
                            extractedDir = extractedDir,
                            type = mediaExtType,
                            showThumbnails = true
                        )
                        _uiState.update { state ->
                            if (!state.restoreState.isRunning) {
                                state
                            } else {
                                state.copy(
                                    restoreState = state.restoreState.copy(
                                        extendedVisualFrames = state.restoreState.extendedVisualFrames +
                                            (archive.id to sampledFrames)
                                    )
                                )
                            }
                        }
                    }
                } else {
                    null
                },
                onProgress = { progress, message ->
                    _uiState.update { state ->
                        state.copy(
                            restoreState = state.restoreState.copy(
                                stage = RestoreStage.RESTORING,
                                isRunning = true,
                                targetArchiveId = archive.id,
                                currentArchive = archive,
                                progressFraction = progress,
                                message = message,
                                bytesRestored = (archive.archiveSizeBytes * progress).toLong(),
                                totalBytes = archive.archiveSizeBytes
                            )
                        )
                    }
                }
            )

            _uiState.update { state ->
                state.copy(
                    restoreState = RestoreUiState(
                        stage = if (outcome.success) RestoreStage.SUCCESS else RestoreStage.FAILED,
                        isRunning = false,
                        targetArchiveId = archive.id,
                        currentArchive = archive,
                        currentIndex = 1,
                        totalCount = 1,
                        progressFraction = if (outcome.success) 1f else state.restoreState.progressFraction,
                        message = outcome.message,
                        completedIds = if (outcome.success) setOf(archive.id) else emptySet(),
                        failedIds = if (outcome.success) emptyMap() else mapOf(archive.id to outcome.message),
                        bytesRestored = if (outcome.success) archive.archiveSizeBytes else 0L,
                        totalBytes = archive.archiveSizeBytes,
                        isEngineFinished = true
                    ),
                    toastMessage = outcome.message
                )
            }
        }
    }

    /**
     * 删除指定归档的本地文件并从仓库索引移除；若归档已锁定防误删则拦截删除并提示用户。
     *
     * @param archive 待删除的归档记录。
     */
    fun deleteArchive(archive: ArchiveRecord) {
        if (archive.isLocked) {
            _uiState.update { it.copy(toastMessage = "该快照已锁定防误删，请先解锁后再删除") }
            return
        }
        viewModelScope.launch {
            val updated = pipelineRepository.deleteArchive(archive)
            updateArchivesState(updated)
            _uiState.update {
                it.copy(toastMessage = if (updated.any { record -> record.id == archive.id }) {
                    "归档已锁定、仍被依赖或无法删除，已保留记录"
                } else "已删除归档")
            }
        }
    }

    /**
     * 在 ViewModel 生命周期内保存舞台偏好，写入失败时保留上次已保存的设置。
     *
     * @param change 只修改展示参数，不重启任何备份或校验作业。
     */
    fun updateWorkshop(change: (WorkshopConfig) -> WorkshopConfig) {
        viewModelScope.launch {
            try {
                settingsRepository.updateWorkshop(change)
            } catch (_: java.io.IOException) {
                _uiState.update { it.copy(toastMessage = "动画设置保存失败，请重试") }
            }
        }
    }

    /**
     * 在页面生命周期内保存性能设置，下一批任务读取新值，当前任务保持原有上限。
     *
     * @param change 仅修改用户操作的字段，保存失败时提示重试。
     */
    fun updatePerformance(change: (PerformanceConfig) -> PerformanceConfig) {
        viewModelScope.launch {
            try {
                settingsRepository.updatePerformance(change)
            } catch (error: java.io.IOException) {
                _uiState.update { it.copy(toastMessage = "并发设置保存失败，请重试") }
            }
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

    /** 当前目录检查任务，由主线程替换，防止较慢的旧卷回调覆盖用户最新选择。 */
    private var directoryCheckJob: Job? = null

    /**
     * 在 ViewModel 生命周期内检查目录，探测与授权均调度到 IO，失败保留原配置。
     * @param dirPath 内置浏览器确认的绝对路径，使用系统选择器时忽略。
     * @param treeUri 本次系统选择返回的目录树，内置浏览器传 null。
     */
    fun updateBackupDirectory(dirPath: String, treeUri: String?) {
        directoryCheckJob?.cancel()
        directoryCheckJob = viewModelScope.launch {
            val resolved = BackupDirectoryAccess.prepare(
                getApplication<Application>(), rootShellHelper, dirPath, treeUri
            )
            if (resolved == null) {
                _uiState.update { it.copy(toastMessage = BackupDirectoryAccess.UNAVAILABLE) }
                return@launch
            }
            try {
                settingsRepository.updateBackupDirectory(resolved, treeUri)
                _uiState.update { it.copy(toastMessage = "已更新备份输出目录") }
            } catch (_: java.io.IOException) {
                _uiState.update { it.copy(toastMessage = "保存目录失败，请检查可用空间") }
            }
        }
    }

    /**
     * 恢复默认本地备份目录：释放旧的 SAF 持久化目录授权，清除 SAF 配置与私有缓存副本，
     * 并移除索引中仅指向 SAF 缓存的过期条目，保留全部本地归档不受影响。
     *
     * 权限释放失败（例如授权已被系统回收）时安全降级继续重置偏好；文件与索引清理在 IO 调度器执行。
     *
     * @return 无返回值；完成后通过 [CrateBackupUiState.toastMessage] 反馈结果。
     */
    fun resetBackupDirectoryToDefault() {
        directoryCheckJob?.cancel()
        directoryCheckJob = viewModelScope.launch {
            val previousSettings = _uiState.value.settings
            val previousTreeUri = previousSettings.backupDirTreeUri
            val previousDirPath = previousSettings.backupDirPath
            if (!previousTreeUri.isNullOrBlank()) {
                runCatching {
                    val uri = Uri.parse(previousTreeUri)
                    getApplication<Application>().contentResolver.releasePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                }
            }
            settingsRepository.resetBackupDirectoryToDefault()
            val defaultDirPath = withContext(Dispatchers.IO) {
                val safCacheRoot = File(
                    getApplication<Application>().filesDir,
                    ArchiveImportSupport.SAF_CACHE_DIR_NAME
                )
                if (safCacheRoot.exists()) {
                    runCatching { safCacheRoot.deleteRecursively() }
                }
                val staleSafIds = catalogStore.loadRecords(pruneMissing = false)
                    .filter { ArchiveImportSupport.isSafCachePath(it.archivePath) }
                    .mapTo(HashSet()) { it.id }
                if (staleSafIds.isNotEmpty()) {
                    catalogStore.removeRecords(staleSafIds)
                }
                settingsRepository.defaultBackupDirPath()
            }
            // 目录或 SAF 来源发生变更时由 observeSettings() 统一触发一次刷新，仅当路径未变时补刷。
            val directoryChanged = !previousTreeUri.isNullOrBlank() || previousDirPath != defaultDirPath
            if (!directoryChanged) {
                refreshArchives()
            }
            _uiState.update { it.copy(toastMessage = "已恢复默认备份目录") }
        }
    }

    /**
     * 更新定时自动增量备份策略配置，并同步调度或取消 WorkManager 周期任务。
     *
     * @param config 新的定时备份配置。
     */
    fun updateScheduleConfig(config: ScheduleBackupConfig) {
        _uiState.update { state ->
            state.copy(settings = state.settings.copy(scheduleConfig = config))
        }
        scheduleBackupManager.applySchedule(config)
        viewModelScope.launch {
            settingsRepository.updateScheduleConfig(config)
        }
    }

    /**
     * 为当前局域网接收端生成包含本机 IP、监听端口、6 位配对码与设备名的配对二维码位图。
     *
     * @return 生成成功返回二维码 [Bitmap]，异常时返回 `null`。
     */
    fun generateLanPairingQr(): Bitmap? {
        val lan = _uiState.value.lanState
        val host = lan.localIp.ifBlank { LanDiscoveryManager.resolveLocalIpv4() }
        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "CrateBackup" }
        val payload = QrPairingPayload(
            host = host,
            port = lan.listenPort,
            code = lan.pairingCode,
            name = deviceName
        )
        return runCatching {
            val uri = QrCodeHelper.encodePairingUri(payload)
            QrCodeHelper.generateQrBitmap(uri)
        }.getOrNull()
    }

    /**
     * 解析扫码或选图识别得到的局域网配对二维码文本，并自动将其加入设备列表以供发送端一键连接。
     *
     * @param raw 扫描或识别出的原始二维码字符串。
     * @return 解析成功返回 [QrPairingPayload]，格式不合法返回 `null`。
     */
    fun handleScannedQrText(raw: String): QrPairingPayload? {
        val payload = QrCodeHelper.decodePairingUri(raw)
        if (payload == null) {
            _uiState.update { it.copy(toastMessage = "未能识别有效的 CrateBackup 配对二维码") }
            return null
        }
        val peer = LanPeer(
            deviceName = payload.name,
            host = payload.host,
            port = payload.port,
            source = "二维码",
            directConnectSupported = true
        )
        // 扫码后自动固定目标设备并持久化配对码，直到用户主动取消。
        lanPinStore.savePinnedPeer(peer)
        lanPinStore.saveTargetPairingCode(payload.code)
        _uiState.update { state ->
            val filtered = state.lanState.discoveredPeers.filterNot {
                it.host == peer.host && it.port == peer.port
            }
            state.copy(
                lanState = state.lanState.copy(
                    pinnedPeer = peer,
                    targetHost = peer.host,
                    targetPort = peer.port,
                    targetPairingCode = payload.code,
                    discoveredPeers = listOf(peer) + filtered,
                    statusMessage = "已扫码固定设备：${payload.name} (${payload.host}:${payload.port})"
                ),
                toastMessage = "已扫码固定：${payload.name}"
            )
        }
        probeLanPeer(peer)
        return payload
    }

    /**
     * 更新省空间块级去重仓（FastCDC）开关。
     *
     * @param enabled 是否启用块级去重仓。
     */
    fun updateCdcDedupeEnabled(enabled: Boolean) {
        _uiState.update { state ->
            state.copy(settings = state.settings.copy(cdcDedupeEnabled = enabled))
        }
        viewModelScope.launch {
            settingsRepository.updateCdcDedupeEnabled(enabled)
        }
    }

    /**
     * 在 IO 协程中核对全部快照后回收孤立块，无法确认访问能力时保留仓库并提示原因。
     */
    fun pruneCdcVault() {
        viewModelScope.launch(Dispatchers.IO) {
            val result = pipelineRepository.pruneCdcVault(_uiState.value.settings.backupDirPath)
            val msg = if (result.ok) {
                "清理完成：移除 ${result.deletedChunks} 个冗余块，释放 ${formatByteSize(result.reclaimedBytes)}"
            } else {
                result.error ?: "清理冗余块失败"
            }
            _uiState.update { it.copy(toastMessage = msg) }
        }
    }

    /**
     * 开启或关闭后台保活前台通知服务，并同步刷新电池优化白名单状态。
     *
     * @param enabled 是否开启后台保活。
     */
    fun updateKeepAliveConfig(enabled: Boolean) {
        val app = getApplication<Application>()
        _uiState.update { state ->
            state.copy(
                settings = state.settings.copy(keepAliveConfig = KeepAliveConfig(enabled)),
                batteryOptimizationIgnored = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(app)
            )
        }
        if (enabled) {
            KeepAliveForegroundService.start(app)
        } else if (backupJob?.isActive != true && !_uiState.value.activeBackup.isRunning) {
            KeepAliveForegroundService.stop(app)
        }
        viewModelScope.launch {
            settingsRepository.updateKeepAliveConfig(KeepAliveConfig(enabled))
        }
    }

    /**
     * 保存云端 / NAS（WebDAV / SFTP / SMB）远程存储配置。
     *
     * @param config 新的远程配置对象。
     */
    fun updateCloudConfig(config: CloudRemoteConfig) {
        _uiState.update { state ->
            state.copy(
                settings = state.settings.copy(cloudConfig = config),
                toastMessage = "已保存 ${config.protocol.label} 配置"
            )
        }
        viewModelScope.launch {
            settingsRepository.updateCloudConfig(config)
        }
    }

    /**
     * 测试当前配置的 WebDAV / SFTP / SMB 远程存储连通性。
     */
    fun testCloudConnection() {
        val cfg = _uiState.value.settings.cloudConfig
        if (cfg.host.isBlank()) {
            _uiState.update { it.copy(toastMessage = "请先填写远程服务器地址") }
            return
        }
        if (_uiState.value.cloudState.isTesting) return
        _uiState.update { state ->
            state.copy(
                cloudState = state.cloudState.copy(
                    isTesting = true,
                    lastTestMessage = "正在连接 ${cfg.protocol.label} (${cfg.host}:${cfg.port})..."
                )
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result = nativeEngine.cloudTestConnection(
                protocol = cfg.protocol.protocolKey,
                host = cfg.host,
                port = cfg.port,
                username = cfg.username,
                password = cfg.password,
                remotePath = cfg.remotePath,
                useTls = cfg.useTls
            )
            val msg = if (result.ok) {
                "连接成功 · 延迟 ${result.latencyMs} ms"
            } else {
                result.error ?: "远程连接失败"
            }
            _uiState.update { state ->
                state.copy(
                    cloudState = state.cloudState.copy(
                        isTesting = false,
                        lastTestSuccess = result.ok,
                        lastTestMessage = msg
                    ),
                    toastMessage = msg
                )
            }
        }
    }

    /**
     * 在 IO 线程基于最新归档索引统一解析待传输归档的增量父链、CDC 限制与文件可读性。
     *
     * 当前云端、FTP 与局域网通道均为单文件传输，目标端导入无法重建增量父链依赖元数据，
     * 因此统一限制不可重建依赖的传输并阻止缺失/循环/不匹配父链、CDC 仅快照及不可读归档。
     *
     * @param archives 用户选中的待传输归档列表。
     * @param channelLabel 传输渠道中文名称（用于生成清晰阻止提示）。
     * @return 预检通过的有序文件清单或明确阻止原因。
     */
    private suspend fun resolveTransferPlan(
        archives: List<ArchiveRecord>,
        channelLabel: String
    ): ArchiveTransferPlan {
        val catalogRecords = runCatching {
            catalogStore.loadRecords(pruneMissing = false)
        }.getOrElse { _uiState.value.archives }
        return ArchiveTransferPlanner.preparePlan(
            selectedArchives = archives,
            catalogRecords = catalogRecords,
            channelLabel = channelLabel,
            supportsIncrementalDependencyRebuild = false
        )
    }

    /**
     * 将选中的多个本地归档按序上传至配置的 WebDAV / SFTP / SMB 远程存储，支持断点续传。
     *
     * 上传前统一在 IO 线程解析增量父链并核对可读性：父链缺失/循环/不匹配、CDC 仅快照、
     * 无法读取选中项及无法在目标端重建依赖的增量归档均明确阻止并提示，绝不静默跳过。
     *
     * @param archives 待上传的归档列表。
     */
    fun uploadArchivesToCloud(archives: List<ArchiveRecord>) {
        if (archives.isEmpty()) {
            _uiState.update { it.copy(toastMessage = "请先选择至少一个待上传的归档") }
            return
        }
        val cfg = _uiState.value.settings.cloudConfig
        if (cfg.host.isBlank()) {
            _uiState.update { it.copy(toastMessage = "请先保存有效的远程服务器配置") }
            return
        }
        if (_uiState.value.cloudState.isTransferring) return

        // 同步置位传输态，避免双击在 IO 协程调度前拉起重复上传任务。
        _uiState.update { state ->
            state.copy(
                cloudState = state.cloudState.copy(
                    isTransferring = true,
                    progressFraction = 0f,
                    bytesTransferred = 0L,
                    totalBytes = 0L,
                    speedBytesPerSec = 0L,
                    statusMessage = "正在校验待上传归档与依赖..."
                )
            )
        }

        cloudTransferJob = viewModelScope.launch(Dispatchers.IO) {
            var terminalUpdated = false
            val cancelFlag = File(getApplication<Application>().cacheDir, "cloud_up_${System.currentTimeMillis()}.flag")
            try {
                when (val plan = resolveTransferPlan(archives, "云端上传")) {
                    is ArchiveTransferPlan.Blocked -> {
                        _uiState.update { state ->
                            state.copy(
                                cloudState = state.cloudState.copy(
                                    isTransferring = false,
                                    progressFraction = 0f,
                                    bytesTransferred = 0L,
                                    totalBytes = 0L,
                                    speedBytesPerSec = 0L,
                                    statusMessage = plan.reason
                                ),
                                toastMessage = plan.reason
                            )
                        }
                        terminalUpdated = true
                        return@launch
                    }

                    is ArchiveTransferPlan.Ready -> {
                        val validPairs = plan.items
                        val totalBytes = validPairs.sumOf { it.second.length().coerceAtLeast(0L) }
                        val totalCount = validPairs.size
                        _uiState.update { state ->
                            state.copy(
                                cloudState = state.cloudState.copy(
                                    totalBytes = totalBytes,
                                    statusMessage = "正在准备上传 $totalCount 个归档至 ${cfg.protocol.label}..."
                                )
                            )
                        }

                        val resumeDir = File(getApplication<Application>().cacheDir, "cratebackup_resume").apply { mkdirs() }
                        var succeeded = 0
                        var failed = 0
                        var cancelled = false
                        var lastError: String? = null
                        var completedBytes = 0L
                        var lastSpeed = 0L

                        for ((idx, pair) in validPairs.withIndex()) {
                            val (archive, localFile) = pair
                            val resumeFile = File(resumeDir, "up_${cfg.protocol.protocolKey}_${localFile.name}.resume.json")
                            val hasCheckpoint = resumeFile.exists()
                            _uiState.update { state ->
                                state.copy(
                                    cloudState = state.cloudState.copy(
                                        hasResumeCheckpoint = hasCheckpoint,
                                        statusMessage = "正在上传 (${idx + 1}/$totalCount)：${archive.appName}"
                                    )
                                )
                            }
                            val result = nativeEngine.cloudUpload(
                                protocol = cfg.protocol.protocolKey,
                                host = cfg.host,
                                port = cfg.port,
                                username = cfg.username,
                                password = cfg.password,
                                remotePath = cfg.remotePath,
                                useTls = cfg.useTls,
                                localFilePath = localFile.absolutePath,
                                remoteFileName = localFile.name,
                                resumeStatePath = resumeFile.absolutePath,
                                cancelFlagPath = cancelFlag.absolutePath,
                                callback = object : BackupProgressCallback {
                                    override fun onProgress(
                                        chunkIndex: Int,
                                        totalChunks: Int,
                                        bytesProcessed: Long,
                                        totalBytes: Long,
                                        speedBytesPerSec: Long
                                    ) {
                                        val batchTotal = this@CrateBackupViewModel._uiState.value.cloudState.totalBytes.coerceAtLeast(1L)
                                        val cumulative = (completedBytes + bytesProcessed).coerceAtMost(batchTotal)
                                        val ratio = (cumulative.toFloat() / batchTotal.toFloat()).coerceIn(0f, 1f)
                                        lastSpeed = speedBytesPerSec
                                        _uiState.update { state ->
                                            state.copy(
                                                cloudState = state.cloudState.copy(
                                                    progressFraction = ratio,
                                                    bytesTransferred = cumulative,
                                                    speedBytesPerSec = speedBytesPerSec,
                                                    statusMessage = "正在上传 (${idx + 1}/$totalCount)：${archive.appName}"
                                                )
                                            )
                                        }
                                    }
                                }
                            )
                            if (result.cancelled) {
                                cancelled = true
                                break
                            } else if (result.ok) {
                                succeeded++
                                completedBytes += result.bytesTransferred.coerceAtLeast(localFile.length())
                                if (result.avgSpeedBytesPerSec > 0L) lastSpeed = result.avgSpeedBytesPerSec
                                resumeFile.delete()
                            } else {
                                failed++
                                lastError = result.error?.takeIf { it.isNotBlank() }
                            }
                        }

                        val msg = when {
                            cancelled -> "已取消 ${cfg.protocol.label} 上传（已完成 $succeeded/$totalCount 个归档，已保留断点）"
                            failed == 0 -> "${cfg.protocol.label} 上传完成：全部 $succeeded 个归档（${formatByteSize(completedBytes)}）"
                            succeeded == 0 && !lastError.isNullOrBlank() -> "${cfg.protocol.label} 上传失败：$lastError（已保留断点）"
                            succeeded == 0 -> "${cfg.protocol.label} 上传失败（已保留断点，下次可续传）"
                            else -> "${cfg.protocol.label} 上传完成：成功 $succeeded 个，失败 $failed 个"
                        }
                        _uiState.update { state ->
                            state.copy(
                                cloudState = state.cloudState.copy(
                                    isTransferring = false,
                                    progressFraction = if (failed == 0 && !cancelled) 1f else state.cloudState.progressFraction,
                                    bytesTransferred = completedBytes,
                                    speedBytesPerSec = lastSpeed,
                                    statusMessage = msg
                                ),
                                toastMessage = msg
                            )
                        }
                        terminalUpdated = true
                    }
                }
            } finally {
                cancelFlag.delete()
                if (!terminalUpdated) {
                    _uiState.update { state ->
                        if (!state.cloudState.isTransferring) state else state.copy(
                            cloudState = state.cloudState.copy(
                                isTransferring = false,
                                speedBytesPerSec = 0L,
                                statusMessage = "${cfg.protocol.label} 上传已中断"
                            )
                        )
                    }
                }
            }
        }
    }

    /**
     * 从配置的 WebDAV / SFTP / SMB 远程存储下载指定归档至本地备份目录，支持断点续传。
     *
     * @param remoteFileName 远程归档文件名。
     */
    fun downloadFromCloud(remoteFileName: String) {
        val cleanName = remoteFileName.trim()
        if (cleanName.isBlank()) {
            _uiState.update { it.copy(toastMessage = "请输入远程文件名") }
            return
        }
        val cfg = _uiState.value.settings.cloudConfig
        if (cfg.host.isBlank()) {
            _uiState.update { it.copy(toastMessage = "请先保存有效的远程服务器配置") }
            return
        }
        if (_uiState.value.cloudState.isTransferring) return

        val backupDirPath = _uiState.value.settings.backupDirPath
        val safeRemoteName = sanitizeExtractedFileName(cleanName)
        _uiState.update { state ->
            state.copy(
                cloudState = state.cloudState.copy(
                    isTransferring = true,
                    progressFraction = 0f,
                    bytesTransferred = 0L,
                    totalBytes = 0L,
                    speedBytesPerSec = 0L,
                    statusMessage = "正在从 ${cfg.protocol.label} 下载 $cleanName..."
                )
            )
        }

        cloudTransferJob = viewModelScope.launch(Dispatchers.IO) {
            val outDir = File(backupDirPath).apply { if (!exists()) mkdirs() }
            val localOut = File(outDir, safeRemoteName)
            val resumeDir = File(getApplication<Application>().cacheDir, "cratebackup_resume").apply { mkdirs() }
            val resumeFile = File(resumeDir, "down_${cfg.protocol.protocolKey}_${localOut.name}.resume.json")
            val cancelFlag = File(getApplication<Application>().cacheDir, "cloud_down_${System.currentTimeMillis()}.flag")
            try {
                _uiState.update { state ->
                    state.copy(
                        cloudState = state.cloudState.copy(
                            hasResumeCheckpoint = resumeFile.exists()
                        )
                    )
                }
                val result = nativeEngine.cloudDownload(
                    protocol = cfg.protocol.protocolKey,
                    host = cfg.host,
                    port = cfg.port,
                    username = cfg.username,
                    password = cfg.password,
                    remotePath = cfg.remotePath,
                    useTls = cfg.useTls,
                    remoteFileName = cleanName,
                    localOutputPath = localOut.absolutePath,
                    resumeStatePath = resumeFile.absolutePath,
                    cancelFlagPath = cancelFlag.absolutePath,
                    callback = object : BackupProgressCallback {
                        override fun onProgress(
                            chunkIndex: Int,
                            totalChunks: Int,
                            bytesProcessed: Long,
                            totalBytes: Long,
                            speedBytesPerSec: Long
                        ) {
                            val ratio = if (totalBytes > 0L) (bytesProcessed.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                            _uiState.update { state ->
                                state.copy(
                                    cloudState = state.cloudState.copy(
                                        progressFraction = ratio,
                                        bytesTransferred = bytesProcessed,
                                        totalBytes = totalBytes,
                                        speedBytesPerSec = speedBytesPerSec,
                                        statusMessage = "下载中 ${formatByteSize(bytesProcessed)}"
                                    )
                                )
                            }
                        }
                    }
                )
                if (result.ok && !result.cancelled) resumeFile.delete()
                val importedArchive = if (result.ok && !result.cancelled) importReceivedArchive(localOut) else null
                val importedSuffix = when {
                    importedArchive != null -> "，已加入恢复仓库"
                    result.ok && !result.cancelled && !localOut.extension.equals("cbak", ignoreCase = true) -> "（文件不是 .cbak 归档，未加入恢复仓库）"
                    result.ok && !result.cancelled -> "（文件已下载，但尚未登记到恢复仓库）"
                    else -> ""
                }
                val msg = when {
                    result.cancelled -> "已取消 ${cfg.protocol.label} 下载（已保留断点）"
                    result.ok -> "${cfg.protocol.label} 下载完成：${localOut.name}（${formatByteSize(result.bytesTransferred)}）$importedSuffix"
                    else -> result.error ?: "远程下载失败（已保留断点）"
                }
                _uiState.update { state ->
                    state.copy(
                        cloudState = state.cloudState.copy(
                            isTransferring = false,
                            hasResumeCheckpoint = resumeFile.exists(),
                            progressFraction = if (result.ok && !result.cancelled) 1f else state.cloudState.progressFraction,
                            bytesTransferred = result.bytesTransferred,
                            speedBytesPerSec = result.avgSpeedBytesPerSec,
                            statusMessage = msg
                        ),
                        toastMessage = msg
                    )
                }
            } finally {
                cancelFlag.delete()
            }
        }
    }

    /**
     * 打开归档内部浏览器并列出该归档（支持 `.cbak` 与去重快照）内的所有目录与文件条目。
     *
     * @param archive 待浏览的归档记录。
     * @param passphrase 若为加密归档则传入解密口令。
     */
    fun openArchiveBrowser(archive: ArchiveRecord, passphrase: String? = null) {
        val effectivePassphrase = passphrase?.takeIf { it.isNotEmpty() }
            ?: _uiState.value.settings.defaultPassphrase.takeIf { it.isNotEmpty() }
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { state ->
                state.copy(
                    archiveBrowserState = ArchiveBrowserUiState(
                        isLoading = true,
                        targetArchive = archive
                    )
                )
            }
            val result = nativeEngine.archiveListEntries(archive.archivePath, effectivePassphrase)
            _uiState.update { state ->
                state.copy(
                    archiveBrowserState = ArchiveBrowserUiState(
                        isLoading = false,
                        targetArchive = archive,
                        entries = result.entries,
                        error = if (result.ok) null else (result.error ?: "读取归档内容失败")
                    )
                )
            }
        }
    }

    /**
     * 更新归档内部浏览器的文件搜索过滤词。
     *
     * @param query 搜索关键词。
     */
    fun updateArchiveBrowserSearch(query: String) {
        _uiState.update { state ->
            state.copy(
                archiveBrowserState = state.archiveBrowserState.copy(searchQuery = query)
            )
        }
    }

    /**
     * 从归档中单独提取指定内部文件至本地路径。
     *
     * @param archive 源归档记录。
     * @param entryPath 归档内部相对路径。
     * @param outputPath 本地提取输出路径（为空时默认保存至备份目录下的 `Extracted/` 子目录）。
     * @param passphrase 可选解密口令。
     */
    fun extractArchiveFile(
        archive: ArchiveRecord,
        entryPath: String,
        outputPath: String? = null,
        passphrase: String? = null
    ) {
        val effectivePassphrase = passphrase?.takeIf { it.isNotEmpty() }
            ?: _uiState.value.settings.defaultPassphrase.takeIf { it.isNotEmpty() }
        val backupDirPath = _uiState.value.settings.backupDirPath

        viewModelScope.launch(Dispatchers.IO) {
            // 在 IO 线程净化文件名并创建父目录，防止主线程 I/O 与 `.` / `..` / `\` / `/` 路径穿越。
            val safeEntryName = sanitizeExtractedFileName(entryPath)
            val resolvedFile = if (!outputPath.isNullOrBlank()) {
                val requested = File(outputPath)
                val parentDir = requested.parentFile ?: File(backupDirPath, "Extracted")
                if (!parentDir.exists()) parentDir.mkdirs()
                File(parentDir, sanitizeExtractedFileName(requested.name))
            } else {
                val extractDir = File(backupDirPath, "Extracted").apply { if (!exists()) mkdirs() }
                File(extractDir, safeEntryName)
            }
            val resolvedOutput = resolvedFile.absolutePath

            _uiState.update { state ->
                state.copy(
                    archiveBrowserState = state.archiveBrowserState.copy(
                        extractingPath = entryPath,
                        error = null
                    )
                )
            }
            val result = nativeEngine.archiveExtractFile(
                archivePath = archive.archivePath,
                entryPath = entryPath,
                outputPath = resolvedOutput,
                passphrase = effectivePassphrase
            )
            val msg = if (result.ok) {
                "已提取 $safeEntryName（${formatByteSize(result.bytesExtracted)}）"
            } else {
                result.error ?: "提取文件失败"
            }
            _uiState.update { state ->
                state.copy(
                    archiveBrowserState = state.archiveBrowserState.copy(
                        extractingPath = null,
                        lastExtractedPath = if (result.ok) result.outputPath else state.archiveBrowserState.lastExtractedPath,
                        error = if (result.ok) null else msg
                    ),
                    toastMessage = msg
                )
            }
        }
    }

    /**
     * 切换并持久化增量备份开关（基于 Rust BLAKE3 文件指纹差异打包）。
     *
     * @param enabled 是否启用增量备份。
     */
    fun updateIncrementalEnabled(enabled: Boolean) {
        _uiState.update { state ->
            state.copy(settings = state.settings.copy(incrementalEnabled = enabled))
        }
        viewModelScope.launch {
            settingsRepository.updateIncrementalEnabled(enabled)
        }
    }

    /**
     * 保存远程 FTP 服务器配置（密码不输出到任何日志）。
     *
     * @param config 新的 FTP 配置。
     */
    fun updateFtpConfig(config: FtpConfig) {
        _uiState.update { state ->
            state.copy(
                settings = state.settings.copy(ftpConfig = config),
                toastMessage = "已保存 FTP 配置"
            )
        }
        viewModelScope.launch {
            settingsRepository.updateFtpConfig(config)
        }
    }

    /**
     * 调用纯 Rust 被动模式 FTP 客户端测试当前配置的远程服务器连通性。
     */
    fun testFtpConnection() {
        val cfg = _uiState.value.settings.ftpConfig
        if (cfg.host.isBlank()) {
            _uiState.update { it.copy(toastMessage = "请先填写 FTP 服务器地址") }
            return
        }
        if (_uiState.value.ftpState.isTesting) return
        _uiState.update { state ->
            state.copy(
                ftpState = state.ftpState.copy(
                    isTesting = true,
                    lastTestMessage = "正在握手连接 ${cfg.host}:${cfg.port}..."
                )
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result = nativeEngine.ftpTestConnection(
                host = cfg.host,
                port = cfg.port,
                username = cfg.username,
                password = cfg.password,
                remoteDir = cfg.remoteDir
            )
            val msg = if (result.ok) {
                "连接成功 · 延迟 ${result.latencyMs} ms"
            } else {
                result.error ?: "FTP 连接失败"
            }
            _uiState.update { state ->
                state.copy(
                    ftpState = state.ftpState.copy(
                        isTesting = false,
                        lastTestSuccess = result.ok,
                        lastTestMessage = msg
                    ),
                    toastMessage = msg
                )
            }
        }
    }

    /**
     * 通过纯 Rust 高速 FTP 客户端将单个本地归档上传至远程服务器（委托给批量上传方法）。
     *
     * @param archive 待上传的归档记录。
     */
    fun uploadArchiveToFtp(archive: ArchiveRecord) {
        uploadArchivesToFtp(listOf(archive))
    }

    /**
     * 通过纯 Rust 高速 FTP 客户端顺序批量上传多个本地归档，实时更新累计字节数、进度与吞吐速率。
     *
     * 上传前统一在 IO 线程解析增量父链并核对可读性：父链缺失/循环/不匹配、CDC 仅快照、
     * 无法读取选中项及无法在目标端重建依赖的增量归档均明确阻止并提示，绝不静默跳过。
     *
     * @param archives 待上传的归档记录列表。
     */
    fun uploadArchivesToFtp(archives: List<ArchiveRecord>) {
        if (archives.isEmpty()) {
            _uiState.update { it.copy(toastMessage = "请先选择至少一个待上传的归档") }
            return
        }
        val cfg = _uiState.value.settings.ftpConfig
        if (cfg.host.isBlank()) {
            _uiState.update { it.copy(toastMessage = "请先保存有效的 FTP 服务器配置") }
            return
        }
        if (_uiState.value.ftpState.isTransferring) return

        // 同步置位传输态，避免双击在 IO 协程启动前创建重复 FTP 上传任务。
        _uiState.update { state ->
            state.copy(
                ftpState = state.ftpState.copy(
                    isTransferring = true,
                    progressFraction = 0f,
                    bytesTransferred = 0L,
                    totalBytes = 0L,
                    speedBytesPerSec = 0L,
                    statusMessage = "正在校验待上传归档与依赖..."
                )
            )
        }

        ftpTransferJob = viewModelScope.launch(Dispatchers.IO) {
            var terminalUpdated = false
            val cancelFlag = File(getApplication<Application>().cacheDir, "ftp_up_batch_${System.currentTimeMillis()}.flag")
            try {
                when (val plan = resolveTransferPlan(archives, "FTP 上传")) {
                    is ArchiveTransferPlan.Blocked -> {
                        _uiState.update { state ->
                            state.copy(
                                ftpState = state.ftpState.copy(
                                    isTransferring = false,
                                    progressFraction = 0f,
                                    bytesTransferred = 0L,
                                    totalBytes = 0L,
                                    speedBytesPerSec = 0L,
                                    statusMessage = plan.reason
                                ),
                                toastMessage = plan.reason
                            )
                        }
                        terminalUpdated = true
                        return@launch
                    }

                    is ArchiveTransferPlan.Ready -> {
                        val validPairs = plan.items
                        val totalBytes = validPairs.sumOf { it.second.length().coerceAtLeast(0L) }
                        val totalCount = validPairs.size
                        _uiState.update { state ->
                            state.copy(
                                ftpState = state.ftpState.copy(
                                    totalBytes = totalBytes,
                                    statusMessage = "正在准备上传 $totalCount 个归档..."
                                )
                            )
                        }

                        var succeeded = 0
                        var failed = 0
                        var cancelled = false
                        var completedBytes = 0L
                        var lastSpeed = 0L
                        val startMs = System.currentTimeMillis()

                        for ((idx, pair) in validPairs.withIndex()) {
                            val (archive, localFile) = pair
                            _uiState.update { state ->
                                state.copy(
                                    ftpState = state.ftpState.copy(
                                        statusMessage = "正在上传 (${idx + 1}/$totalCount)：${archive.appName}"
                                    )
                                )
                            }
                            val result = nativeEngine.ftpUpload(
                                host = cfg.host,
                                port = cfg.port,
                                username = cfg.username,
                                password = cfg.password,
                                remoteDir = cfg.remoteDir,
                                localFilePath = localFile.absolutePath,
                                remoteFileName = localFile.name,
                                cancelFlagPath = cancelFlag.absolutePath,
                                callback = object : BackupProgressCallback {
                                    override fun onProgress(
                                        chunkIndex: Int,
                                        totalChunks: Int,
                                        bytesProcessed: Long,
                                        totalBytes: Long,
                                        speedBytesPerSec: Long
                                    ) {
                                        val cumulative = (completedBytes + bytesProcessed).coerceAtMost(
                                            this@CrateBackupViewModel._uiState.value.ftpState.totalBytes.coerceAtLeast(1L)
                                        )
                                        val batchTotal = this@CrateBackupViewModel._uiState.value.ftpState.totalBytes.coerceAtLeast(1L)
                                        val ratio = (cumulative.toFloat() / batchTotal.toFloat()).coerceIn(0f, 1f)
                                        lastSpeed = speedBytesPerSec
                                        _uiState.update { state ->
                                            state.copy(
                                                ftpState = state.ftpState.copy(
                                                    progressFraction = ratio,
                                                    bytesTransferred = cumulative,
                                                    speedBytesPerSec = speedBytesPerSec,
                                                    statusMessage = "正在上传 (${idx + 1}/$totalCount)：${archive.appName}"
                                                )
                                            )
                                        }
                                    }
                                }
                            )
                            if (result.cancelled) {
                                cancelled = true
                                break
                            } else if (result.ok) {
                                succeeded++
                                completedBytes += result.bytesTransferred.coerceAtLeast(localFile.length())
                                if (result.avgSpeedBytesPerSec > 0L) lastSpeed = result.avgSpeedBytesPerSec
                            } else {
                                failed++
                            }
                        }

                        val elapsedSec = ((System.currentTimeMillis() - startMs).coerceAtLeast(1L)) / 1000.0
                        val avgSpeed = if (completedBytes > 0L) (completedBytes / elapsedSec).toLong() else lastSpeed
                        val msg = when {
                            cancelled -> "已取消 FTP 上传（已完成 $succeeded/$totalCount 个归档）"
                            failed == 0 -> "FTP 批量上传完成：全部 $succeeded 个归档（${formatByteSize(completedBytes)} · ${formatByteSize(avgSpeed)}/s）"
                            succeeded == 0 -> "FTP 上传失败（共 $failed 个归档未成功）"
                            else -> "FTP 上传完成：成功 $succeeded 个，失败 $failed 个（${formatByteSize(completedBytes)}）"
                        }
                        _uiState.update { state ->
                            state.copy(
                                ftpState = state.ftpState.copy(
                                    isTransferring = false,
                                    progressFraction = if (failed == 0 && !cancelled) 1f else state.ftpState.progressFraction,
                                    bytesTransferred = completedBytes,
                                    totalBytes = totalBytes,
                                    speedBytesPerSec = avgSpeed,
                                    statusMessage = msg
                                ),
                                toastMessage = msg
                            )
                        }
                        terminalUpdated = true
                    }
                }
            } finally {
                cancelFlag.delete()
                if (!terminalUpdated) {
                    _uiState.update { state ->
                        if (!state.ftpState.isTransferring) state else state.copy(
                            ftpState = state.ftpState.copy(
                                isTransferring = false,
                                speedBytesPerSec = 0L,
                                statusMessage = "FTP 上传已中断"
                            )
                        )
                    }
                }
            }
        }
    }

    /**
     * 通过纯 Rust 高速 FTP 客户端从远程目录下载指定归档文件至本地备份目录。
     *
     * @param remoteFileName 远程归档文件名。
     */
    fun downloadFromFtp(remoteFileName: String) {
        val cleanName = remoteFileName.trim()
        if (cleanName.isBlank()) {
            _uiState.update { it.copy(toastMessage = "请输入远程文件名") }
            return
        }
        val cfg = _uiState.value.settings.ftpConfig
        if (cfg.host.isBlank()) {
            _uiState.update { it.copy(toastMessage = "请先保存有效的 FTP 服务器配置") }
            return
        }
        if (_uiState.value.ftpState.isTransferring) return

        val backupDirPath = _uiState.value.settings.backupDirPath
        val safeRemoteName = sanitizeExtractedFileName(cleanName)
        _uiState.update { state ->
            state.copy(
                ftpState = state.ftpState.copy(
                    isTransferring = true,
                    progressFraction = 0f,
                    bytesTransferred = 0L,
                    totalBytes = 0L,
                    speedBytesPerSec = 0L,
                    statusMessage = "正在从 FTP 下载 $cleanName..."
                )
            )
        }

        ftpTransferJob = viewModelScope.launch(Dispatchers.IO) {
            val outDir = File(backupDirPath).apply { if (!exists()) mkdirs() }
            val localOut = File(outDir, safeRemoteName)
            val cancelFlag = File(getApplication<Application>().cacheDir, "ftp_down_${System.currentTimeMillis()}.flag")
            try {
                val result = nativeEngine.ftpDownload(
                    host = cfg.host,
                    port = cfg.port,
                    username = cfg.username,
                    password = cfg.password,
                    remoteDir = cfg.remoteDir,
                    remoteFileName = cleanName,
                    localOutputPath = localOut.absolutePath,
                    cancelFlagPath = cancelFlag.absolutePath,
                    callback = object : BackupProgressCallback {
                        override fun onProgress(
                            chunkIndex: Int,
                            totalChunks: Int,
                            bytesProcessed: Long,
                            totalBytes: Long,
                            speedBytesPerSec: Long
                        ) {
                            val ratio = if (totalBytes > 0L) (bytesProcessed.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                            _uiState.update { state ->
                                state.copy(
                                    ftpState = state.ftpState.copy(
                                        progressFraction = ratio,
                                        bytesTransferred = bytesProcessed,
                                        totalBytes = totalBytes,
                                        speedBytesPerSec = speedBytesPerSec,
                                        statusMessage = "下载中 ${formatByteSize(bytesProcessed)}"
                                    )
                                )
                            }
                        }
                    }
                )
                val importedArchive = if (result.ok && !result.cancelled) importReceivedArchive(localOut) else null
                val importedSuffix = when {
                    importedArchive != null -> "，已加入恢复仓库"
                    result.ok && !result.cancelled && !localOut.extension.equals("cbak", ignoreCase = true) -> "（文件不是 .cbak 归档，未加入恢复仓库）"
                    result.ok && !result.cancelled -> "（文件已下载，但尚未登记到恢复仓库）"
                    else -> ""
                }
                val msg = when {
                    result.cancelled -> "已取消 FTP 下载"
                    result.ok -> "FTP 下载完成：${localOut.name}（${formatByteSize(result.bytesTransferred)}）$importedSuffix"
                    else -> result.error ?: "FTP 下载失败"
                }
                _uiState.update { state ->
                    state.copy(
                        ftpState = state.ftpState.copy(
                            isTransferring = false,
                            progressFraction = if (result.ok && !result.cancelled) 1f else state.ftpState.progressFraction,
                            bytesTransferred = result.bytesTransferred,
                            speedBytesPerSec = result.avgSpeedBytesPerSec,
                            statusMessage = msg
                        ),
                        toastMessage = msg
                    )
                }
            } finally {
                cancelFlag.delete()
            }
        }
    }

    /**
     * 固定用户选定的局域网设备并持久化，同时立即发起 TCP 连通性与延迟探测。
     *
     * 直接点选自动发现的设备时无需强制输入配对码，发送端会自动走免配对码直连模式。
     *
     * @param peer 用户点击选中的局域网设备。
     */
    fun pinLanPeer(peer: LanPeer) {
        val pinned = peer.copy(directConnectSupported = peer.directConnectSupported || peer.source != "手动")
        lanPinStore.savePinnedPeer(pinned)
        _uiState.update { state ->
            val merged = mergePinnedIntoList(state.lanState.discoveredPeers, pinned)
            state.copy(
                lanState = state.lanState.copy(
                    pinnedPeer = pinned,
                    targetHost = pinned.host,
                    targetPort = pinned.port,
                    discoveredPeers = merged,
                    statusMessage = if (state.lanState.targetPairingCode.isBlank()) {
                        "已固定设备：${pinned.deviceName}（免配对码直连）"
                    } else {
                        "已固定设备：${pinned.deviceName}（已保存配对码）"
                    }
                ),
                toastMessage = "已固定设备：${pinned.deviceName}"
            )
        }
        probeLanPeer(pinned)
    }

    /**
     * 取消当前固定的局域网设备并清除持久化记录。
     *
     * @param clearPairingCode 是否同时清除已保存的配对码（默认保留以便仅换机重选）。
     */
    fun unpinLanPeer(clearPairingCode: Boolean = false) {
        lanPinStore.clearPinnedPeer()
        if (clearPairingCode) {
            lanPinStore.saveTargetPairingCode("")
        }
        _uiState.update { state ->
            state.copy(
                lanState = state.lanState.copy(
                    pinnedPeer = null,
                    targetPairingCode = if (clearPairingCode) "" else state.lanState.targetPairingCode,
                    statusMessage = "已取消固定设备"
                ),
                toastMessage = "已取消固定设备"
            )
        }
    }

    /**
     * 更新并持久化当前发送目标 IP 地址（若与已固定设备不同则保留输入框值）。
     *
     * @param host 用户输入的目标 IPv4 或主机名。
     */
    fun updateLanTargetHost(host: String) {
        _uiState.update { state ->
            state.copy(lanState = state.lanState.copy(targetHost = host))
        }
    }

    /**
     * 更新当前发送目标端口。
     *
     * @param port 用户输入的端口号。
     */
    fun updateLanTargetPort(port: Int) {
        _uiState.update { state ->
            state.copy(lanState = state.lanState.copy(targetPort = port))
        }
    }

    /**
     * 更新并持久化目标设备的 6 位配对码（直到用户显式清除或修改）。
     *
     * @param code 配对码文本；留空表示对自动发现设备走免配对码直连。
     */
    fun updateLanTargetPairingCode(code: String) {
        val clean = code.filter(Char::isDigit).take(6)
        lanPinStore.saveTargetPairingCode(clean)
        _uiState.update { state ->
            state.copy(lanState = state.lanState.copy(targetPairingCode = clean))
        }
    }

    /**
     * 清除已固定的目标配对码。
     */
    fun clearLanTargetPairingCode() {
        lanPinStore.saveTargetPairingCode("")
        _uiState.update { state ->
            state.copy(
                lanState = state.lanState.copy(targetPairingCode = ""),
                toastMessage = "已清除固定配对码"
            )
        }
    }

    /**
     * 手动刷新本机接收端 6 位配对码（默认保持稳定不再每次重启变化）。
     */
    fun regenerateLanPairingCode() {
        val next = lanPinStore.regenerateReceiverPairingCode()
        _uiState.update { state ->
            state.copy(
                lanState = state.lanState.copy(pairingCode = next),
                toastMessage = "已刷新本机配对码"
            )
        }
    }

    /**
     * 切换本机接收端是否允许同局域网免配对码直连。
     *
     * @param enabled 为 `true` 时允许其他设备点选本机后免配对码直接发送。
     */
    fun updateAllowDirectLan(enabled: Boolean) {
        lanPinStore.saveAllowDirectLan(enabled)
        _uiState.update { state ->
            state.copy(
                lanState = state.lanState.copy(allowDirectLan = enabled),
                toastMessage = if (enabled) "已开启免配对码直连（同局域网）" else "已关闭免配对码直连，需输入 6 位配对码"
            )
        }
    }

    /**
     * 切换可选 Wi-Fi Direct（P2P）点对点直连通道开关（默认关闭）。
     *
     * 关闭时立即释放 P2P 通道、停止扫描并解散直连组，确保零额外耗电与干扰。
     *
     * @param enabled 是否开启可选 Wi-Fi Direct 直连通道。
     */
    fun updateWifiDirectEnabled(enabled: Boolean) {
        lanPinStore.saveWifiDirectEnabled(enabled)
        if (enabled) {
            val started = wifiDirectManager.start()
            _uiState.update { state ->
                state.copy(
                    lanState = state.lanState.copy(wifiDirectEnabled = started)
                )
            }
        } else {
            wifiDirectManager.stopAndRelease()
            _uiState.update { state ->
                state.copy(
                    lanState = state.lanState.copy(
                        wifiDirectEnabled = false,
                        wifiDirectConnected = false,
                        wifiDirectIsGroupOwner = false,
                        wifiDirectGroupOwnerIp = "",
                        wifiDirectStatus = "已关闭（默认不开启）",
                        wifiDirectPeers = emptyList()
                    )
                )
            }
        }
    }

    /**
     * 在可选 Wi-Fi Direct 模式下创建本机点对点直连组（适用于接收端）。
     */
    fun createWifiDirectGroup() {
        if (!_uiState.value.lanState.wifiDirectEnabled) {
            updateWifiDirectEnabled(true)
        }
        wifiDirectManager.createDirectGroup()
    }

    /**
     * 在可选 Wi-Fi Direct 模式下扫描周边直连设备（适用于发送端）。
     */
    fun discoverWifiDirectPeers() {
        if (!_uiState.value.lanState.wifiDirectEnabled) {
            updateWifiDirectEnabled(true)
        }
        wifiDirectManager.discoverPeers()
    }

    /**
     * 向指定 Wi-Fi Direct 设备发起点对点直连。
     *
     * @param deviceAddress 目标 P2P MAC 地址。
     * @param displayName 显示名称。
     */
    fun connectWifiDirectPeer(deviceAddress: String, displayName: String) {
        wifiDirectManager.connectToPeer(deviceAddress, displayName)
    }

    /**
     * 主动在发送端探测指定局域网设备 TCP 连通性与往返延迟并更新列表与固定卡片状态。
     *
     * 为避免与正在进行的控制握手冲突，发送中会跳过探测。
     *
     * @param peer 待探测设备。
     */
    fun probeLanPeer(peer: LanPeer) {
        if (_uiState.value.lanState.isSending) return
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { state ->
                if (state.lanState.pinnedPeer?.host == peer.host && state.lanState.pinnedPeer.port == peer.port) {
                    state.copy(lanState = state.lanState.copy(isProbingPeer = true))
                } else {
                    state
                }
            }
            val rttMs = lanDiscoveryManager.probePeerTcp(peer.host, peer.port, timeoutMs = 900)
            val reachable = rttMs != null
            _uiState.update { state ->
                val updatedList = state.lanState.discoveredPeers.map { item ->
                    if (item.host == peer.host && item.port == peer.port) {
                        item.copy(latencyMs = rttMs, reachable = reachable)
                    } else {
                        item
                    }
                }
                val updatedPinned = state.lanState.pinnedPeer?.let { pinned ->
                    if (pinned.host == peer.host && pinned.port == peer.port) {
                        pinned.copy(latencyMs = rttMs, reachable = reachable)
                    } else {
                        pinned
                    }
                }
                state.copy(
                    lanState = state.lanState.copy(
                        isProbingPeer = false,
                        pinnedPeer = updatedPinned,
                        discoveredPeers = updatedList
                    )
                )
            }
        }
    }

    /**
     * 启动局域网设备自动发现（并行运行 Android NSD `_cratebackup._tcp.` 与 Rust UDP 45871 广播发现）。
     *
     * 启动扫描时保留用户已固定或已扫码添加的配对设备，并对新发现设备执行轻量 TCP 延迟探测。
     */
    fun startLanPeerScan() {
        stopLanPeerScan()
        lanDiscoveryManager.clearDiscoveredPeers(preserveQrPeers = true)
        val localIp = LanDiscoveryManager.resolveLocalIpv4()
        val listenPort = if (_uiState.value.lanState.isReceiving) _uiState.value.lanState.listenPort else 0
        lanDiscoveryManager.updateSelfEndpoint(localIp, listenPort)
        _uiState.update { state ->
            val kept = buildList {
                state.lanState.pinnedPeer?.let(::add)
                state.lanState.discoveredPeers
                    .filter { it.source == "二维码" }
                    .forEach { qr ->
                        if (none { it.host == qr.host && it.port == qr.port }) add(qr)
                    }
            }
            state.copy(
                lanState = state.lanState.copy(
                    isScanning = true,
                    localIp = localIp,
                    discoveredPeers = kept,
                    statusMessage = "正在搜索附近局域网设备..."
                )
            )
        }
        lanDiscoveryManager.startNsdDiscovery { peers ->
            // 停止扫描后仍可能收到晚到的 NSD 回调，此处拦截避免覆盖界面状态或触发多余探测。
            if (!_uiState.value.lanState.isScanning) return@startNsdDiscovery
            val pinned = _uiState.value.lanState.pinnedPeer
            val combined = if (pinned != null) mergePinnedIntoList(peers, pinned) else peers
            _uiState.update { state ->
                state.copy(
                    lanState = state.lanState.copy(
                        discoveredPeers = combined,
                        statusMessage = if (state.lanState.isReceiving || state.lanState.isSending) {
                            state.lanState.statusMessage
                        } else {
                            "已发现 ${combined.size} 台附近设备"
                        }
                    )
                )
            }
            combined.forEach { peer ->
                if (peer.latencyMs == null) probeLanPeer(peer)
            }
        }
        lanScanJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                val mergedRaw = lanDiscoveryManager.discoverUdpPeers(timeoutMs = 1_500L)
                val pinned = _uiState.value.lanState.pinnedPeer
                val merged = if (pinned != null) mergePinnedIntoList(mergedRaw, pinned) else mergedRaw
                val snapshot = _uiState.value.lanState
                // 仅在空闲未传输时做轻量 TCP 连通性探测，避免空连接打扰正在进行的 CBL2 接收握手。
                val probed = if (snapshot.isSending || snapshot.isReceiving) {
                    merged
                } else {
                    coroutineScope {
                        merged.map { peer ->
                            async {
                                val rtt = lanDiscoveryManager.probePeerTcp(peer.host, peer.port, timeoutMs = 600)
                                peer.copy(latencyMs = rtt, reachable = rtt != null)
                            }
                        }.awaitAll()
                    }
                }
                _uiState.update { state ->
                    val updatedPinned = state.lanState.pinnedPeer?.let { currentPin ->
                        probed.firstOrNull { it.host == currentPin.host && it.port == currentPin.port } ?: currentPin
                    }
                    val status = if (state.lanState.isReceiving || state.lanState.isSending) {
                        state.lanState.statusMessage
                    } else if (probed.isEmpty()) {
                        "正在搜索附近局域网设备（请确认对端已开启接收且授予本地网络权限）..."
                    } else {
                        "已发现 ${probed.size} 台附近设备，点击即可固定并免密直连"
                    }
                    state.copy(
                        lanState = state.lanState.copy(
                            pinnedPeer = updatedPinned,
                            discoveredPeers = probed,
                            statusMessage = status
                        )
                    )
                }
                delay(1_200L)
            }
        }
    }

    /**
     * 停止局域网设备自动发现并注销 NSD 监听器。
     */
    fun stopLanPeerScan() {
        lanScanJob?.cancel()
        lanScanJob = null
        lanDiscoveryManager.stopNsdDiscovery()
        _uiState.update { state ->
            state.copy(
                lanState = state.lanState.copy(
                    isScanning = false,
                    statusMessage = if (state.lanState.isReceiving || state.lanState.isSending) {
                        state.lanState.statusMessage
                    } else {
                        "已停止局域网扫描"
                    }
                )
            )
        }
    }

    /**
     * 开启本机 Rust `CBL2` 局域网持续接收端，支持连续接收多文件批量传输。
     *
     * 性能优化点：
     * - 全程持有 `WIFI_MODE_FULL_LOW_LATENCY` 高性能 Wi-Fi 锁，避免网卡省电降速；
     * - 将归档入库（`importReceivedArchive`）投递至异步 [Channel] 后台队列，避免每收完一个文件阻塞下一连接；
     * - 开启「允许免配对码直连」时同时接受 6 位配对码与 `CBL2_DIRECT` 令牌，兼顾扫码与一键直连。
     */
    fun startLanReceiver() {
        if (_uiState.value.lanState.isReceiving) return
        val localIp = LanDiscoveryManager.resolveLocalIpv4()
        val port = _uiState.value.lanState.listenPort
        val pairingCode = _uiState.value.lanState.pairingCode.ifBlank {
            lanPinStore.loadOrCreateReceiverPairingCode()
        }
        val allowDirect = _uiState.value.lanState.allowDirectLan
        val acceptedCodeSpec = if (allowDirect) {
            "$pairingCode\n$DIRECT_LAN_AUTH_TOKEN"
        } else {
            pairingCode
        }
        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "CrateBackup" }
        val saveDir = File(_uiState.value.settings.backupDirPath).apply { if (!exists()) mkdirs() }
        val cancelFlag = File(getApplication<Application>().cacheDir, "lan_recv_${System.currentTimeMillis()}.flag")
        currentLanCancelFlagFile = cancelFlag
        lanDiscoveryManager.updateSelfEndpoint(localIp, port)
        lanDiscoveryManager.acquireWifiPerfLock()

        _uiState.update { state ->
            state.copy(
                lanState = state.lanState.copy(
                    isReceiving = true,
                    localIp = localIp,
                    listenPort = port,
                    pairingCode = pairingCode,
                    progressFraction = 0f,
                    bytesTransferred = 0L,
                    totalBytes = 0L,
                    speedBytesPerSec = 0L,
                    statusMessage = if (allowDirect) {
                        "接收端已就绪（$localIp:$port · 支持免密直连 / 配对码 $pairingCode）"
                    } else {
                        "接收端已就绪（$localIp:$port · 配对码 $pairingCode）"
                    }
                )
            )
        }

        lanDiscoveryManager.registerNsdService(deviceName, port)
        // 持续广播信标直到接收端停止：同时运行 Rust 受限广播与 Kotlin 定向子网广播以兼容更多路由器。
        lanBeaconJob = viewModelScope.launch(Dispatchers.IO) {
            val directedLoop = launch {
                while (isActive && !cancelFlag.exists()) {
                    lanDiscoveryManager.sendDirectedUdpBeacon(deviceName, port, allowDirect = allowDirect)
                    delay(800L)
                }
            }
            try {
                while (isActive && !cancelFlag.exists()) {
                    val ok = nativeEngine.lanBroadcastBeacon(
                        deviceName = deviceName,
                        tcpPort = port,
                        durationMs = 30_000L,
                        cancelFlagPath = cancelFlag.absolutePath
                    )
                    if (!ok && isActive && !cancelFlag.exists()) {
                        Log.w(LAN_LOG_TAG, "Rust UDP 信标广播本轮返回失败，将在短暂延迟后重试")
                        delay(1_000L)
                    }
                }
            } finally {
                directedLoop.cancel()
            }
        }

        lanReceiveJob = viewModelScope.launch(Dispatchers.IO) {
            val importChannel = Channel<File>(capacity = Channel.UNLIMITED)
            // 异步入库消费者：收完文件后立即回到 Rust accept 循环，杜绝每文件 I/O 阻塞下一文件传输。
            val importJob = launch(Dispatchers.IO) {
                for (file in importChannel) {
                    runCatching { importReceivedArchive(file) }
                        .onFailure { err ->
                            Log.w(LAN_LOG_TAG, "异步入库归档失败: ${err.javaClass.simpleName}: ${err.message}")
                        }
                }
            }
            var receivedCount = 0
            var cumulativeBytes = 0L
            var lastReceivedFile: File? = null
            var fatalMessage: String? = null
            try {
                while (isActive && !cancelFlag.exists()) {
                    val result = nativeEngine.lanReceiveOnce(
                        bindPort = port,
                        pairingCode = acceptedCodeSpec,
                        saveDir = saveDir.absolutePath,
                        timeoutMs = 30_000L,
                        cancelFlagPath = cancelFlag.absolutePath,
                        callback = object : BackupProgressCallback {
                            override fun onProgress(
                                chunkIndex: Int,
                                totalChunks: Int,
                                bytesProcessed: Long,
                                totalBytes: Long,
                                speedBytesPerSec: Long
                            ) {
                                val ratio = if (totalBytes > 0L) {
                                    (bytesProcessed.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                } else {
                                    0f
                                }
                                val steadySpeed = recvSpeedSmoother.sample(
                                    rawSpeedBytesPerSec = speedBytesPerSec,
                                    nowMs = System.currentTimeMillis()
                                )
                                _uiState.update { state ->
                                    state.copy(
                                        lanState = state.lanState.copy(
                                            progressFraction = ratio,
                                            bytesTransferred = bytesProcessed,
                                            totalBytes = totalBytes,
                                            speedBytesPerSec = speedBytesPerSec,
                                            displaySpeedBytesPerSec = steadySpeed,
                                            statusMessage = "正在接收第 ${receivedCount + 1} 个文件：${formatByteSize(bytesProcessed)} / ${formatByteSize(totalBytes)}"
                                        )
                                    )
                                }
                            }
                        }
                    )

                    if (result.cancelled || cancelFlag.exists()) {
                        break
                    }

                    if (result.ok) {
                        val receivedFile = result.savedFilePath.takeIf { it.isNotBlank() }
                            ?.let(::File)
                            ?: result.fileName.takeIf { it.isNotBlank() }?.let { File(saveDir, it) }
                        if (receivedFile != null) {
                            lastReceivedFile = receivedFile
                            importChannel.trySend(receivedFile)
                        }
                        receivedCount++
                        cumulativeBytes += result.bytesTransferred.coerceAtLeast(0L)
                        recvSpeedSmoother.reset()
                        val latestMsg = "已接收 $receivedCount 个文件（累计 ${formatByteSize(cumulativeBytes)} · ${formatByteSize(result.avgSpeedBytesPerSec)}/s），继续等待下一文件..."
                        _uiState.update { state ->
                            state.copy(
                                lanState = state.lanState.copy(
                                    isReceiving = true,
                                    progressFraction = 1f,
                                    bytesTransferred = result.bytesTransferred,
                                    totalBytes = result.bytesTransferred,
                                    speedBytesPerSec = result.avgSpeedBytesPerSec,
                                    displaySpeedBytesPerSec = result.avgSpeedBytesPerSec,
                                    statusMessage = latestMsg,
                                    lastReceivedPath = receivedFile?.absolutePath
                                )
                            )
                        }
                        continue
                    }

                    val rawError = result.error.orEmpty()
                    val lower = rawError.lowercase()
                    if (lower.contains("timed out waiting for peer")) {
                        continue
                    }

                    Log.w(LAN_LOG_TAG, "局域网接收单次异常: $rawError")
                    if (isFatalLanBindOrPermissionError(rawError)) {
                        fatalMessage = formatLanErrorMessage(rawError, isReceiver = true)
                        break
                    }

                    val friendly = formatLanErrorMessage(rawError, isReceiver = true)
                    _uiState.update { state ->
                        state.copy(
                            lanState = state.lanState.copy(
                                statusMessage = "$friendly，正在继续监听..."
                            ),
                            toastMessage = friendly
                        )
                    }
                    delay(200L)
                }

                val endMsg = when {
                    fatalMessage != null -> fatalMessage
                    receivedCount > 0 -> "局域网接收已停止：共接收 $receivedCount 个文件（${formatByteSize(cumulativeBytes)}）"
                    else -> "已关闭本机接收端"
                }
                _uiState.update { state ->
                    state.copy(
                        lanState = state.lanState.copy(
                            isReceiving = false,
                            progressFraction = if (receivedCount > 0 && fatalMessage == null) 1f else 0f,
                            speedBytesPerSec = if (fatalMessage != null) 0L else state.lanState.speedBytesPerSec,
                            statusMessage = endMsg,
                            lastReceivedPath = lastReceivedFile?.absolutePath ?: state.lanState.lastReceivedPath
                        ),
                        toastMessage = endMsg
                    )
                }
            } finally {
                // 使用 NonCancellable 包裹异步入库等待与 Wi-Fi 锁释放，避免 stopLanReceiver() 取消协程时泄漏锁和临时标记。
                withContext(NonCancellable) {
                    importChannel.close()
                    importJob.join()
                    lanDiscoveryManager.unregisterNsdService()
                    lanDiscoveryManager.updateSelfEndpoint(localIp, 0)
                    lanDiscoveryManager.releaseWifiPerfLock()
                    lanBeaconJob?.cancel()
                    lanBeaconJob = null
                    withContext(Dispatchers.IO) {
                        cancelFlag.delete()
                    }
                    if (currentLanCancelFlagFile == cancelFlag) {
                        currentLanCancelFlagFile = null
                    }
                }
            }
        }
    }

    /**
     * 停止本机局域网接收端与 UDP/NSD 信标广播。
     */
    fun stopLanReceiver() {
        currentLanCancelFlagFile?.let { flag ->
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { flag.writeText("cancel", Charsets.UTF_8) }
            }
        }
        lanDiscoveryManager.unregisterNsdService()
        lanBeaconJob?.cancel()
        lanBeaconJob = null
        lanReceiveJob?.cancel()
        lanReceiveJob = null
        _uiState.update { state ->
            state.copy(
                lanState = state.lanState.copy(
                    isReceiving = false,
                    statusMessage = "已停止本机接收"
                )
            )
        }
    }

    /**
     * 主动取消当前正在进行的局域网批量发送任务。
     */
    fun cancelLanSend() {
        currentLanSendCancelFlagFile?.let { flag ->
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { flag.writeText("cancel", Charsets.UTF_8) }
            }
        }
        lanSendJob?.cancel()
        lanSendJob = null
        _uiState.update { state ->
            state.copy(
                lanState = state.lanState.copy(
                    isSending = false,
                    speedBytesPerSec = 0L,
                    statusMessage = "已取消局域网发送"
                ),
                toastMessage = "已取消局域网发送"
            )
        }
    }

    /**
     * 通过纯 Rust `CBL1` 高速协议向指定局域网对端发送单个归档文件（委托给批量发送方法）。
     *
     * @param archive 待发送的归档记录。
     * @param host 目标设备局域网 IP。
     * @param port 目标设备监听端口。
     * @param pairingCode 6 位配对码（严禁输出到日志）。
     */
    fun sendArchiveToLanPeer(
        archive: ArchiveRecord,
        host: String,
        port: Int,
        pairingCode: String
    ) {
        sendArchivesToLanPeer(listOf(archive), host, port, pairingCode)
    }

    /**
     * 通过纯 Rust `CBL2` 高速协议顺序批量向指定局域网对端发送多个归档文件，
     * 实时更新批次进度、累计字节数、原生传输速率与可读错误提示；
     *
     * 发送前统一在 IO 线程解析增量父链并核对可读性：父链缺失/循环/不匹配、CDC 仅快照、
     * 无法读取选中项及无法在对端重建依赖的增量归档均明确阻止并提示，绝不静默跳过或误报迁移成功。
     *
     * 断线重连与断点续传保障：
     * - 传输中途遭遇瞬时断开（网络抖动、超时、管道重置、`CBL2` 分片截断等）时自动执行最多
     *   [MAX_RECONNECT_ATTEMPTS] 次指数退避重连（`1s -> 2s -> 3s -> 4s -> 5s`）；
     * - 每次重试前主动探测对端 TCP 端口可达性，并在保持当前进度条不归零的前提下由 Rust `CBL2`
     *   通过 `skip_mask` 断点续传已完成条带；
     * - 遇到配对码错误或权限被拦截等永久错误立即快速失败，避免无效空转。
     *
     * @param archives 待发送的归档记录列表。
     * @param host 目标设备局域网 IP。
     * @param port 目标设备监听端口。
     * @param pairingCode 6 位配对码（留空表示免配对码直连，严禁输出到日志）。
     */
    fun sendArchivesToLanPeer(
        archives: List<ArchiveRecord>,
        host: String,
        port: Int,
        pairingCode: String
    ) {
        if (archives.isEmpty()) {
            _uiState.update { it.copy(toastMessage = "请先选择至少一个待发送的归档") }
            return
        }
        val cleanHost = host.trim()
        val cleanCode = pairingCode.trim()
        if (cleanHost.isBlank() || port !in 1..65535) {
            _uiState.update { it.copy(toastMessage = "请先选择或填写有效的接收端 IP 与端口") }
            return
        }
        // 留空配对码时自动使用同局域网免配对码直连令牌，无需手动输入。
        val effectiveCode = cleanCode.ifBlank { DIRECT_LAN_AUTH_TOKEN }
        val localIp = LanDiscoveryManager.resolveLocalIpv4()
        if (cleanHost == localIp && _uiState.value.lanState.isReceiving && port == _uiState.value.lanState.listenPort) {
            _uiState.update { it.copy(toastMessage = "目标地址为本机自身，请填写另一台设备的 IP") }
            return
        }
        if (_uiState.value.lanState.isSending) return

        // 同步置位发送态，防止双击并发创建两条局域网发送通道。
        _uiState.update { state ->
            state.copy(
                lanState = state.lanState.copy(
                    isSending = true,
                    isConnecting = false,
                    isReconnecting = false,
                    reconnectAttempt = 0,
                    maxReconnectAttempts = MAX_RECONNECT_ATTEMPTS,
                    progressFraction = 0f,
                    bytesTransferred = 0L,
                    totalBytes = 0L,
                    speedBytesPerSec = 0L,
                    displaySpeedBytesPerSec = 0L,
                    statusMessage = "正在校验待发送归档与依赖..."
                )
            )
        }

        lanSendJob = viewModelScope.launch(Dispatchers.IO) {
            var terminalUpdated = false
            var wifiLockAcquired = false
            val cancelFlag = File(getApplication<Application>().cacheDir, "lan_send_batch_${System.currentTimeMillis()}.flag")
            currentLanSendCancelFlagFile = cancelFlag
            sendSpeedSmoother.reset()
            try {
                when (val plan = resolveTransferPlan(archives, "局域网发送")) {
                    is ArchiveTransferPlan.Blocked -> {
                        _uiState.update { state ->
                            state.copy(
                                lanState = state.lanState.copy(
                                    isSending = false,
                                    isConnecting = false,
                                    isReconnecting = false,
                                    reconnectAttempt = 0,
                                    progressFraction = 0f,
                                    bytesTransferred = 0L,
                                    totalBytes = 0L,
                                    speedBytesPerSec = 0L,
                                    displaySpeedBytesPerSec = 0L,
                                    statusMessage = plan.reason
                                ),
                                toastMessage = plan.reason
                            )
                        }
                        terminalUpdated = true
                        return@launch
                    }

                    is ArchiveTransferPlan.Ready -> {
                        val validPairs = plan.items
                        val totalBytes = validPairs.sumOf { it.second.length().coerceAtLeast(0L) }
                        val totalCount = validPairs.size
                        _uiState.update { state ->
                            state.copy(
                                lanState = state.lanState.copy(
                                    isConnecting = true,
                                    totalBytes = totalBytes,
                                    statusMessage = "正在与 $cleanHost:$port 建立直连通道（共 $totalCount 个归档）..."
                                )
                            )
                        }

                        lanDiscoveryManager.acquireWifiPerfLock()
                        wifiLockAcquired = true

                        var succeeded = 0
                        var failed = 0
                        var completedBytes = 0L
                        var lastSpeed = 0L
                        var lastErrorMessage: String? = null
                        var abortedEarly = false
                        var cancelled = false
                        val startMs = System.currentTimeMillis()

                        for ((idx, pair) in validPairs.withIndex()) {
                            if (!isActive || cancelFlag.exists()) {
                                cancelled = true
                                break
                            }
                            val (archive, localFile) = pair
                            var fileSucceeded = false
                            var fileFatal = false
                            var reconnectAttempt = 0

                            while (!fileSucceeded && !fileFatal && isActive && !cancelFlag.exists()) {
                                _uiState.update { state ->
                                    state.copy(
                                        lanState = state.lanState.copy(
                                            isConnecting = idx == 0 || reconnectAttempt > 0,
                                            isReconnecting = false,
                                            reconnectAttempt = reconnectAttempt,
                                            statusMessage = if (reconnectAttempt > 0) {
                                                "正在重新握手并断点续传 (${idx + 1}/$totalCount)：${archive.appName}"
                                            } else {
                                                "正在连接并发送 (${idx + 1}/$totalCount)：${archive.appName}"
                                            }
                                        )
                                    )
                                }
                                val result = nativeEngine.lanSendFile(
                                    host = cleanHost,
                                    port = port,
                                    pairingCode = effectiveCode,
                                    localFilePath = localFile.absolutePath,
                                    displayFileName = localFile.name,
                                    cancelFlagPath = cancelFlag.absolutePath,
                                    callback = object : BackupProgressCallback {
                                        override fun onProgress(
                                            chunkIndex: Int,
                                            totalChunks: Int,
                                            bytesProcessed: Long,
                                            totalBytes: Long,
                                            speedBytesPerSec: Long
                                        ) {
                                            val batchTotal = this@CrateBackupViewModel._uiState.value.lanState.totalBytes.coerceAtLeast(1L)
                                            val cumulative = (completedBytes + bytesProcessed).coerceAtMost(batchTotal)
                                            val ratio = (cumulative.toFloat() / batchTotal.toFloat()).coerceIn(0f, 1f)
                                            lastSpeed = speedBytesPerSec
                                            val steadySpeed = sendSpeedSmoother.sample(
                                                rawSpeedBytesPerSec = speedBytesPerSec,
                                                nowMs = System.currentTimeMillis()
                                            )
                                            _uiState.update { state ->
                                                state.copy(
                                                    lanState = state.lanState.copy(
                                                        isConnecting = bytesProcessed <= 0L,
                                                        isReconnecting = false,
                                                        progressFraction = ratio,
                                                        bytesTransferred = cumulative,
                                                        speedBytesPerSec = speedBytesPerSec,
                                                        displaySpeedBytesPerSec = steadySpeed,
                                                        statusMessage = "正在发送 (${idx + 1}/$totalCount)：${archive.appName}"
                                                    )
                                                )
                                            }
                                        }
                                    }
                                )
                                if (result.cancelled || cancelFlag.exists()) {
                                    cancelled = true
                                    break
                                }
                                if (result.ok) {
                                    fileSucceeded = true
                                    succeeded++
                                    completedBytes += result.bytesTransferred.coerceAtLeast(localFile.length())
                                    if (result.avgSpeedBytesPerSec > 0L) lastSpeed = result.avgSpeedBytesPerSec
                                } else {
                                    val rawError = result.error.orEmpty()
                                    // 仅记录错误类别与目标端点，严禁输出配对码。
                                    Log.w(
                                        LAN_LOG_TAG,
                                        "局域网发送异常 (${idx + 1}/$totalCount, attempt=$reconnectAttempt) -> $cleanHost:$port, error=$rawError"
                                    )
                                    val friendly = formatLanErrorMessage(rawError, isReceiver = false)
                                    lastErrorMessage = friendly

                                    if (isFatalLanSendError(rawError)) {
                                        fileFatal = true
                                        failed++
                                        abortedEarly = true
                                        break
                                    }

                                    if (isReconnectableLanError(rawError) && reconnectAttempt < MAX_RECONNECT_ATTEMPTS) {
                                        reconnectAttempt++
                                        sendSpeedSmoother.reset()
                                        val backoffMs = (reconnectAttempt * 1_000L).coerceAtMost(5_000L)
                                        _uiState.update { state ->
                                            state.copy(
                                                lanState = state.lanState.copy(
                                                    isConnecting = false,
                                                    isReconnecting = true,
                                                    reconnectAttempt = reconnectAttempt,
                                                    speedBytesPerSec = 0L,
                                                    displaySpeedBytesPerSec = 0L,
                                                    statusMessage = "连接中断，正在自动重连 ($reconnectAttempt/$MAX_RECONNECT_ATTEMPTS) 并准备断点续传..."
                                                )
                                            )
                                        }
                                        delay(backoffMs)
                                    } else {
                                        failed++
                                        abortedEarly = true
                                        break
                                    }
                                }
                            }

                            if (cancelled || abortedEarly) {
                                break
                            }
                        }

                        val elapsedSec = ((System.currentTimeMillis() - startMs).coerceAtLeast(1L)) / 1000.0
                        val avgSpeed = if (completedBytes > 0L) (completedBytes / elapsedSec).toLong() else lastSpeed
                        val detailSuffix = lastErrorMessage?.let { "：$it" }.orEmpty()
                        val msg = when {
                            cancelled -> "已取消局域网发送（已完成 $succeeded / $totalCount 个归档）"
                            failed == 0 -> "局域网批量发送完成：全部 $succeeded 个归档（${formatByteSize(completedBytes)} · ${formatByteSize(avgSpeed)}/s）"
                            succeeded == 0 -> "局域网发送失败$detailSuffix"
                            abortedEarly -> "局域网发送已中断（成功 $succeeded，失败 $failed）$detailSuffix"
                            else -> "局域网发送完成：成功 $succeeded 个，失败 $failed 个（${formatByteSize(completedBytes)}）$detailSuffix"
                        }
                        _uiState.update { state ->
                            state.copy(
                                lanState = state.lanState.copy(
                                    isSending = false,
                                    isConnecting = false,
                                    isReconnecting = false,
                                    reconnectAttempt = 0,
                                    progressFraction = if (failed == 0 && !cancelled) 1f else state.lanState.progressFraction,
                                    bytesTransferred = completedBytes,
                                    totalBytes = totalBytes,
                                    speedBytesPerSec = if (completedBytes > 0L) avgSpeed else 0L,
                                    displaySpeedBytesPerSec = if (completedBytes > 0L) avgSpeed else 0L,
                                    statusMessage = msg
                                ),
                                toastMessage = msg
                            )
                        }
                        terminalUpdated = true
                    }
                }
            } finally {
                sendSpeedSmoother.reset()
                if (wifiLockAcquired) {
                    lanDiscoveryManager.releaseWifiPerfLock()
                }
                cancelFlag.delete()
                if (currentLanSendCancelFlagFile == cancelFlag) {
                    currentLanSendCancelFlagFile = null
                }
                if (!terminalUpdated) {
                    _uiState.update { state ->
                        if (!state.lanState.isSending) state else state.copy(
                            lanState = state.lanState.copy(
                                isSending = false,
                                isConnecting = false,
                                isReconnecting = false,
                                reconnectAttempt = 0,
                                speedBytesPerSec = 0L,
                                displaySpeedBytesPerSec = 0L
                            )
                        )
                    }
                }
                lanSendJob = null
            }
        }
    }

    /**
     * 当用户在 Android 17+ 拒绝本地网络权限时更新界面提示文案。
     */
    fun notifyLocalNetworkPermissionDenied() {
        val msg = "未授予“访问本地网络”权限，局域网自动发现与扫码直传无法工作"
        _uiState.update { state ->
            state.copy(
                lanState = state.lanState.copy(statusMessage = msg),
                toastMessage = msg
            )
        }
    }

    /**
     * 在后台运行 Rust 合成数据集 4 套件性能压测，并实时更新性能实验室界面状态与结果表。
     *
     * @param suite 压测套件（`all` | `local_full` | `incremental` | `ftp` | `lan`）。
     * @param workload 负载模型（`all` | `small_files` | `large_files` | `mixed`）。
     * @param scale 数据规模（`quick` | `standard`）。
     */
    fun runBenchmarkSuite(suite: String, workload: String, scale: String) {
        if (_uiState.value.benchmarkState.isRunning) return
        _uiState.update { state ->
            state.copy(
                benchmarkState = BenchmarkUiState(
                    isRunning = true,
                    selectedSuite = suite,
                    selectedWorkload = workload,
                    selectedScale = scale,
                    progressFraction = 0.05f,
                    statusMessage = "正在运行 Rust 压测 ($suite · $workload · $scale)..."
                )
            )
        }
        benchmarkJob = viewModelScope.launch(Dispatchers.IO) {
            val workDir = File(getApplication<Application>().cacheDir, "cratebackup_bench_ui").apply { mkdirs() }
            val cancelFlag = File(workDir, "bench_ui_cancel_${System.currentTimeMillis()}.flag")
            try {
                val report = nativeEngine.runBenchmarkSuite(
                    workDir = workDir.absolutePath,
                    suite = suite,
                    workload = workload,
                    scale = scale,
                    cancelFlagPath = cancelFlag.absolutePath,
                    callback = object : BackupProgressCallback {
                        override fun onProgress(
                            chunkIndex: Int,
                            totalChunks: Int,
                            bytesProcessed: Long,
                            totalBytes: Long,
                            speedBytesPerSec: Long
                        ) {
                            val ratio = if (totalChunks > 0) (chunkIndex.toFloat() / totalChunks.toFloat()).coerceIn(0f, 1f) else 0f
                            _uiState.update { state ->
                                state.copy(
                                    benchmarkState = state.benchmarkState.copy(
                                        progressFraction = ratio.coerceAtLeast(0.05f),
                                        statusMessage = "Rust 压测进行中 ($chunkIndex/$totalChunks)..."
                                    )
                                )
                            }
                        }
                    }
                )
                val msg = if (report.ok) {
                    "压测完成：共 ${report.results.size} 项，总耗时 ${report.totalElapsedMs} ms"
                } else {
                    report.error ?: "压测执行失败"
                }
                _uiState.update { state ->
                    state.copy(
                        benchmarkState = BenchmarkUiState(
                            isRunning = false,
                            selectedSuite = suite,
                            selectedWorkload = workload,
                            selectedScale = scale,
                            progressFraction = if (report.ok) 1f else 0f,
                            statusMessage = msg,
                            totalElapsedMs = report.totalElapsedMs,
                            results = report.results,
                            error = report.error
                        ),
                        toastMessage = msg
                    )
                }
            } finally {
                cancelFlag.delete()
            }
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
        val flagsToWrite = listOfNotNull(
            currentCancelFlagFile,
            currentRestoreCancelFlagFile,
            currentLanCancelFlagFile,
            currentLanSendCancelFlagFile
        )
        if (flagsToWrite.isNotEmpty()) {
            // 将取消标记写入移至守护线程，避免在 ViewModel 销毁的主线程执行同步文件 I/O。
            Thread({
                flagsToWrite.forEach { flag ->
                    runCatching { flag.writeText("cancel", Charsets.UTF_8) }
                }
            }, "CrateBackup-CancelFlags").apply {
                isDaemon = true
                start()
            }
        }
        lanDiscoveryManager.release()
        wifiDirectManager.stopAndRelease()
        backupJob?.cancel()
        batchRestoreJob?.cancel()
        verificationJob?.cancel()
        appsScanJob?.cancel()
        archivesRefreshJob?.cancel()
        dataSizeJob?.cancel()
        lanScanJob?.cancel()
        lanReceiveJob?.cancel()
        lanBeaconJob?.cancel()
        lanSendJob?.cancel()
        ftpTransferJob?.cancel()
        cloudTransferJob?.cancel()
        benchmarkJob?.cancel()
        super.onCleared()
    }

    companion object {
        private const val LAN_LOG_TAG = "CrateBackup.Lan"
        private const val MAX_CONSECUTIVE_LAN_FAILURES = 2
        private const val MAX_RECONNECT_ATTEMPTS = 5
        /** 与 Rust `lan_transfer.rs` 对齐的同局域网免配对码直连协商令牌。 */
        const val DIRECT_LAN_AUTH_TOKEN = "__CBL2_DIRECT__"

        /**
         * 判断局域网传输错误是否适合触发自动重连与 `CBL2` 断点续传。
         *
         * @param raw Rust 层返回的原始错误文本。
         * @return 瞬时断线/超时/连接重置/分片失败等可恢复错误返回 `true`；权限与配对码错误返回 `false`。
         */
        fun isReconnectableLanError(raw: String): Boolean {
            if (isFatalLanSendError(raw)) return false
            val lower = raw.lowercase()
            return lower.contains("timed out") ||
                lower.contains("connection reset") ||
                lower.contains("broken pipe") ||
                lower.contains("connection aborted") ||
                lower.contains("connection refused") ||
                lower.contains("unexpected eof") ||
                lower.contains("stripe") ||
                lower.contains("truncated") ||
                lower.contains("unreachable") ||
                lower.contains("failed to fill whole buffer") ||
                lower.contains("resource temporarily unavailable") ||
                OS_ERROR_TIMEOUT_REGEX.containsMatchIn(lower) ||
                OS_ERROR_REFUSED_REGEX.containsMatchIn(lower) ||
                OS_ERROR_UNREACHABLE_REGEX.containsMatchIn(lower)
        }

        /**
         * 将已固定的设备置顶合并到设备列表中，确保即使暂未收到信标也能保持可见与固定状态。
         *
         * @param peers 最新扫描得到的设备列表。
         * @param pinned 用户当前固定的设备。
         * @return 置顶并保留连通性信息的合并列表。
         */
        fun mergePinnedIntoList(peers: List<LanPeer>, pinned: LanPeer): List<LanPeer> {
            val matched = peers.firstOrNull { it.host == pinned.host && it.port == pinned.port }
            val top = if (matched != null) {
                pinned.copy(
                    deviceName = matched.deviceName.ifBlank { pinned.deviceName },
                    latencyMs = matched.latencyMs ?: pinned.latencyMs,
                    reachable = matched.reachable ?: pinned.reachable,
                    directConnectSupported = matched.directConnectSupported || pinned.directConnectSupported
                )
            } else {
                pinned
            }
            val rest = peers.filterNot { it.host == pinned.host && it.port == pinned.port }
            return listOf(top) + rest
        }

        private val OS_ERROR_PERM_REGEX = Regex("\\bos error (1|13)\\b")
        private val OS_ERROR_REFUSED_REGEX = Regex("\\bos error 111\\b")
        private val OS_ERROR_TIMEOUT_REGEX = Regex("\\bos error 110\\b")
        private val OS_ERROR_UNREACHABLE_REGEX = Regex("\\bos error (101|113)\\b")
        private val OS_ERROR_ADDR_IN_USE_REGEX = Regex("\\bos error 98\\b")

        /**
         * 将 Rust 局域网传输或绑定错误转换为面向用户的可读中文说明。
         *
         * @param raw Rust 层返回的原始错误消息。
         * @param isReceiver 是否来自接收端流程。
         * @return 可直接展示在界面的中文排查提示。
         */
        fun formatLanErrorMessage(raw: String, isReceiver: Boolean = false): String {
            val lower = raw.lowercase()
            return when {
                lower.contains("permission denied") ||
                    lower.contains("operation not permitted") ||
                    lower.contains("eperm") ||
                    lower.contains("eacces") ||
                    OS_ERROR_PERM_REGEX.containsMatchIn(lower) ->
                    "本地网络权限被系统拦截，请授予“访问本地网络”权限后重试"

                lower.contains("peer rejected pairing code") ||
                    lower.contains("pairing code verification failed") ||
                    lower.contains("auth") ->
                    "配对码校验失败，请确认与接收端当前显示的 6 位配对码一致"

                lower.contains("connection refused") || OS_ERROR_REFUSED_REGEX.containsMatchIn(lower) ->
                    "对端拒绝连接，请确认接收端已开启「本机局域网接收」且端口一致"

                lower.contains("timed out") || OS_ERROR_TIMEOUT_REGEX.containsMatchIn(lower) ->
                    "连接超时，请确认两台设备在同一局域网、接收端已开启且均已允许本地网络权限"

                lower.contains("unreachable") || OS_ERROR_UNREACHABLE_REGEX.containsMatchIn(lower) ->
                    "无法到达对端设备，请检查 Wi-Fi 连接或路由器 AP 隔离设置"

                lower.contains("address already in use") || OS_ERROR_ADDR_IN_USE_REGEX.containsMatchIn(lower) ->
                    "监听端口已被占用，请先停止已有接收任务或稍后重试"

                raw.isNotBlank() ->
                    if (isReceiver) "接收异常：$raw" else raw

                else ->
                    if (isReceiver) "局域网接收失败，请检查网络与权限" else "局域网连接失败，请检查对端状态与网络权限"
            }
        }

        /**
         * 判断局域网发送错误是否属于不可通过继续尝试后续文件恢复的致命错误。
         *
         * @param raw Rust 层返回的原始错误消息。
         * @return 权限拒绝或配对码错误返回 `true`，触发快速失败。
         */
        fun isFatalLanSendError(raw: String): Boolean {
            val lower = raw.lowercase()
            return lower.contains("permission denied") ||
                lower.contains("operation not permitted") ||
                lower.contains("eperm") ||
                lower.contains("eacces") ||
                OS_ERROR_PERM_REGEX.containsMatchIn(lower) ||
                lower.contains("peer rejected pairing code") ||
                lower.contains("pairing code verification failed")
        }

        /**
         * 判断接收端错误是否属于无法继续监听的致命绑定或权限错误。
         *
         * @param raw Rust 层返回的原始错误消息。
         * @return 若必须终止接收循环则返回 `true`。
         */
        fun isFatalLanBindOrPermissionError(raw: String): Boolean {
            val lower = raw.lowercase()
            return lower.contains("permission denied") ||
                lower.contains("operation not permitted") ||
                lower.contains("eperm") ||
                lower.contains("eacces") ||
                OS_ERROR_PERM_REGEX.containsMatchIn(lower) ||
                lower.contains("address already in use") ||
                OS_ERROR_ADDR_IN_USE_REGEX.containsMatchIn(lower)
        }

        /**
         * 将平铺归档列表按 `sessionId` 聚合为 [BackupSession] 列表（按批次最新时间倒序）。
         *
         * 对于旧版未写入 `sessionId` 的历史归档，自动使用创建日期 `legacy_yyyyMMdd` 分桶归组，
         * 确保新旧归档均能在批次列表中清晰展示。
         *
         * @param archives 平铺的归档记录列表。
         * @return 按 [BackupSession.createdAtEpochMs] 降序排列的批次会话列表。
         */
        fun groupArchivesIntoSessions(
            archives: List<ArchiveRecord>,
            failures: List<BackupFailureRecord> = emptyList()
        ): List<BackupSession> {
            if (archives.isEmpty() && failures.isEmpty()) return emptyList()
            val grouped = archives.groupBy { record ->
                record.sessionId.ifBlank { legacyDayBucket(record.createdAtEpochMs) }
            }
            val failedBySession = failures.groupBy { it.sessionId }
            val sessionIds = grouped.keys + failedBySession.keys
            return sessionIds.map { bucketId ->
                val items = grouped[bucketId].orEmpty()
                val failedItems = failedBySession[bucketId].orEmpty().sortedByDescending { it.createdAtEpochMs }
                val sortedItems = items.sortedByDescending { it.createdAtEpochMs }
                val latestEpoch = maxOf(
                    sortedItems.firstOrNull()?.createdAtEpochMs ?: 0L,
                    failedItems.firstOrNull()?.createdAtEpochMs ?: 0L
                )
                val label = sortedItems.firstNotNullOfOrNull { it.sessionLabel.takeIf(String::isNotBlank) }
                    ?: failedItems.firstNotNullOfOrNull { it.sessionLabel.takeIf(String::isNotBlank) }
                    ?: formatLegacyDayLabel(latestEpoch)
                val primaryMode = if (sortedItems.any { it.backupMode == BackupMode.ROOT } || failedItems.any { it.backupMode == BackupMode.ROOT }) {
                    BackupMode.ROOT
                } else if (sortedItems.any { it.backupMode == BackupMode.SHIZUKU } || failedItems.any { it.backupMode == BackupMode.SHIZUKU }) {
                    BackupMode.SHIZUKU
                } else {
                    BackupMode.NON_ROOT
                }
                BackupSession(
                    sessionId = bucketId,
                    label = label,
                    createdAtEpochMs = latestEpoch,
                    backupMode = primaryMode,
                    archives = sortedItems,
                    totalSizeBytes = sortedItems.sumOf { it.archiveSizeBytes.coerceAtLeast(0L) },
                    encryptedCount = sortedItems.count { it.encrypted },
                    failedApps = failedItems
                )
            }.sortedByDescending { it.createdAtEpochMs }
        }

        /** 将连续的小体积应用按上限编组并行；大应用或未知体积项始终单独成组串行。 */
        fun buildBackupBatches(
            apps: List<AppItem>,
            scopes: Map<String, AppBackupScope>,
            allowSmallAppParallelism: Boolean = true,
            maxParallel: Int = 3
        ): List<List<AppItem>> {
            val batches = mutableListOf<List<AppItem>>()
            val pending = mutableListOf<AppItem>()
            fun flush() {
                if (pending.isNotEmpty()) {
                    batches.add(pending.toList())
                    pending.clear()
                }
            }
            val limit = maxParallel.coerceIn(1, 4)
            for (app in apps) {
                val scope = scopes[app.appKey] ?: AppBackupScope()
                val knownSize = (!scope.includeApk || app.apkSizeBytes > 0L) &&
                    (!scope.includeData || app.dataSizeBytes >= 0L)
                val size = (if (scope.includeApk) app.apkSizeBytes.coerceAtLeast(0L) else 0L) +
                    (if (scope.includeData) app.dataSizeBytes.coerceAtLeast(0L) else 0L)
                val small = allowSmallAppParallelism && knownSize && size < 100L * 1024L * 1024L
                if (small) {
                    pending.add(app)
                    if (pending.size >= limit) flush()
                } else {
                    flush()
                    batches.add(listOf(app))
                }
            }
            flush()
            return batches
        }

        /**
         * 根据失败原因推断面向用户的排查建议，委托给 [BackupFailureDetails.possibleCauseForReason] 以保持前后台规则一致。
         *
         * @param reason 失败原因文本。
         * @return 排查建议文案。
         */
        fun possibleCauseFor(reason: String): String =
            BackupFailureDetails.possibleCauseForReason(reason)

        /**
         * 为无 `sessionId` 的旧版归档计算按天分桶键（`legacy_yyyyMMdd`）。
         *
         * @param createdAtEpochMs 归档创建时间戳（毫秒）。
         * @return 旧归档日期分桶键。
         */
        fun legacyDayBucket(createdAtEpochMs: Long): String {
            val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(createdAtEpochMs))
            return "legacy_$day"
        }

        /**
         * 为按天分桶的旧版归档生成可读中文批次标题。
         *
         * @param createdAtEpochMs 归档创建时间戳（毫秒）。
         * @return 形如 `"2026-12-09 历史备份"` 的批次标签。
         */
        private fun formatLegacyDayLabel(createdAtEpochMs: Long): String {
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(createdAtEpochMs))
            return "$day 历史备份"
        }

        /**
         * 构造批量备份结束时的终态 [ActiveBackupState]，保留累计处理的字节总量与压缩体积对比摘要，
         * 避免完成态界面出现 `0 B / 0 B` 的统计重置。
         *
         * @param totalApps 本批次待处理应用总数。
         * @param completedPackages 成功完成的应用 `appKey` 集合。
         * @param failedPackages 失败应用 `appKey` 到原因的映射。
         * @param cancelled 是否因用户取消而结束。
         * @param batchProcessedBytes 累计已处理的原始字节数。
         * @param batchTotalBytes 批次总原始字节数。
         * @param batchCompressedBytes 累计生成的归档文件总字节数。
         * @param avgSpeedBytesPerSec 本批次平均吞吐速率（字节/秒）。
         * @param fallbackState 取消或失败时用于保留最后分片进度的前置状态。
         * @param itemUnit 终态摘要中的计数单位（纯应用批次传 `"应用"`，含扩展数据时传 `"项"`）。
         * @return 规范化的终态 [ActiveBackupState]。
         */
        fun buildBatchTerminalState(
            totalApps: Int,
            completedPackages: Set<String>,
            failedPackages: Map<String, String>,
            cancelled: Boolean,
            batchProcessedBytes: Long,
            batchTotalBytes: Long,
            batchCompressedBytes: Long,
            avgSpeedBytesPerSec: Long,
            fallbackState: ActiveBackupState = ActiveBackupState(),
            itemUnit: String = "应用"
        ): ActiveBackupState {
            val finalStage = when {
                cancelled -> BackupStage.CANCELLED
                completedPackages.isEmpty() && failedPackages.isNotEmpty() -> BackupStage.FAILED
                else -> BackupStage.COMPLETED
            }
            val sizeSummary = if (batchProcessedBytes > 0L && batchCompressedBytes > 0L) {
                "（${formatByteSize(batchProcessedBytes)} → ${formatByteSize(batchCompressedBytes)}）"
            } else {
                ""
            }
            val summaryMessage = when (finalStage) {
                BackupStage.CANCELLED -> "已取消打包（已完成 ${completedPackages.size}/$totalApps）"
                BackupStage.FAILED -> "打包失败（${failedPackages.values.firstOrNull() ?: "请检查存储与权限"}）"
                else -> if (failedPackages.isEmpty()) {
                    "全部 ${completedPackages.size} 个${itemUnit}已封箱归档$sizeSummary"
                } else {
                    "完成 ${completedPackages.size} 个，失败 ${failedPackages.size} 个$sizeSummary"
                }
            }

            val isCompleted = finalStage == BackupStage.COMPLETED
            return ActiveBackupState(
                isRunning = false,
                currentApp = null,
                currentIndex = totalApps,
                totalApps = totalApps,
                stage = finalStage,
                chunkIndex = if (isCompleted) 64 else fallbackState.chunkIndex,
                totalChunks = 64,
                progressFraction = if (isCompleted) 1f else fallbackState.progressFraction,
                bytesProcessed = if (isCompleted) batchProcessedBytes else fallbackState.bytesProcessed,
                totalBytes = if (isCompleted) batchTotalBytes.coerceAtLeast(batchProcessedBytes) else fallbackState.totalBytes,
                speedBytesPerSec = if (isCompleted) avgSpeedBytesPerSec else fallbackState.speedBytesPerSec,
                statusMessage = summaryMessage,
                completedPackages = completedPackages,
                failedPackages = failedPackages,
                batchProgressFraction = if (cancelled) fallbackState.batchProgressFraction else 1f
            )
        }

        /**
         * 净化归档提取或远程下载的单一文件名，防御 `.`、`..`、`/` 与 `\` 造成的路径穿越。
         *
         * @param rawPath 原始相对路径或文件名。
         * @return 安全的不含路径分隔符的单个文件名。
         */
        internal fun sanitizeExtractedFileName(rawPath: String): String {
            val baseName = rawPath
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace('\u0000', '_')
                .trim()
            return if (baseName.isEmpty() || baseName == "." || baseName == "..") {
                "extracted_file"
            } else {
                baseName
            }
        }

        /**
         * 将字节数格式化为易读的 B / KB / MB / GB 字符串。
         *
         * @param bytes 字节数。
         * @return 格式化后的体积文本。
         */
        fun formatByteSize(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            return when {
                safe < 1024L -> "$safe B"
                safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
                safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
                else -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
            }
        }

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
