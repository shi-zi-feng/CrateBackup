package io.cratebackup.app.worker

import android.content.Context
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import io.cratebackup.app.R
import io.cratebackup.app.data.ArchiveCatalogStore
import io.cratebackup.app.data.ArchiveOperationGate
import io.cratebackup.app.data.BackupFailureStore
import io.cratebackup.app.data.BackupPipelineRepository
import io.cratebackup.app.data.BatchConcurrency
import io.cratebackup.app.data.DualTrackBackupScheduler
import io.cratebackup.app.data.InstalledAppScanner
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.data.RootStoragePathResolver
import io.cratebackup.app.data.SafMirrorHelper
import io.cratebackup.app.data.SettingsRepository
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupFailureDetails
import io.cratebackup.app.domain.BackupFailureRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.nativebridge.DefaultRustNativeEngine
import io.cratebackup.app.service.KeepAliveForegroundService
import io.cratebackup.app.shizuku.ShizukuShellHelper
import io.cratebackup.app.widget.CrateBackupWidgetProvider
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 定时自动增量备份与版本保留清理后台 Worker。
 *
 * 完整执行链路：
 * 1. 校验触发条件：若非强制执行（[ScheduleBackupManager.INPUT_FORCE_RUN]），则检查定时开关与夜间时段（`00:00..05:59`）；
 * 2. 尝试通过 [setForeground] 提升为 `dataSync` 前台任务以绕过 WorkManager 10 分钟限制（Android 12+ 后台受限时安全降级）；
 * 3. 确定目标应用集合：优先对历史已备份应用执行增量更新，若仓库为空则备份全部第三方用户应用；
 * 4. 复核所选模式的权限与加密凭据，按前台共用的设备并发额度执行增量打包。
 * 5. 全部目标完成才允许清理，保护锁定记录及所有保留版本依赖的增量链；
 *    在仓库索引与磁盘快照一致时允许回收孤立数据块；
 * 6. 在 `finally` 中释放临时取消标记、刷新桌面小组件统计并恢复后台守护通知文案。
 *
 * @property appContext 应用上下文。
 * @property params WorkManager 任务参数。
 */
class ScheduledBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    /**
     * 执行定时或一键触发的后台增量备份与过期快照清理。
     *
     * 结构化协程等待在途备份与取消标记写入结束后才清理。Shizuku 授权失效时沿用可访问内容的备份降级。
     * @return Root 模式缺少授权、缺少加密凭据、备份未全部完成（含镜像失败）或出现异常时返回 [Result.failure]，条件不满足时跳过，取消时传播取消异常。
     */
    override suspend fun doWork(): Result {
        val forceRun = inputData.getBoolean(ScheduleBackupManager.INPUT_FORCE_RUN, false)
        val settingsRepository = SettingsRepository(applicationContext)
        val settings = try {
            settingsRepository.settingsFlow.first()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return Result.success()
        }

        if (!forceRun) {
            if (!settings.scheduleConfig.enabled) {
                Log.i(TAG, "定时自动备份已关闭，跳过本次调度")
                return Result.success()
            }
            val currentHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            if (settings.scheduleConfig.nightOnly && !isNightHour(currentHour)) {
                Log.i(TAG, "当前本地时间 ${currentHour}h 不在夜间时段 (00:00..05:59)，跳过本次自动备份")
                return Result.success()
            }
        }

        val rootShellHelper = RootShellHelper()
        val shizukuShellHelper = ShizukuShellHelper()
        val nativeEngine = DefaultRustNativeEngine()
        val catalogStore = ArchiveCatalogStore(
            File(applicationContext.filesDir, CATALOG_FILE_NAME)
        )
        // 与前台备份共用同一失败索引文件，确保定时/一键增量备份失败后可在纸箱仓库查看明细。
        val failureStore = BackupFailureStore(
            File(applicationContext.filesDir, FAILURES_FILE_NAME)
        )
        val safMirrorHelper = SafMirrorHelper(applicationContext)
        val appScanner = InstalledAppScanner(applicationContext, rootShellHelper)
        val pipelineRepository = BackupPipelineRepository(
            workCacheDir = File(applicationContext.cacheDir, "cratebackup_work"),
            nativeEngine = nativeEngine,
            rootShellHelper = rootShellHelper,
            catalogStore = catalogStore,
            safMirrorHelper = safMirrorHelper,
            shizukuShellHelper = shizukuShellHelper,
            nativeLibraryDir = applicationContext.applicationInfo.nativeLibraryDir?.let(::File)
        )

        val cancelFlagFile = File(
            applicationContext.cacheDir,
            "cancel_scheduled_${UUID.randomUUID()}.flag"
        )

        try {
            CrateBackupWidgetProvider.requestUpdate(
                applicationContext,
                statusOverride = CrateBackupWidgetProvider.STATUS_RUNNING_INCREMENTAL
            )
            KeepAliveForegroundService.updateStatus(applicationContext, "正在执行后台自动增量备份...")
            tryPromoteToForeground("正在准备后台自动增量备份...")

            val rootAvailable = settings.mode == BackupMode.ROOT && rootShellHelper.isRootAvailable()
            // ColorOS 可能在任务排队期间回收授权；此时不能继续生成缺失私有数据的备份。
            if (settings.mode == BackupMode.ROOT && !rootAvailable) {
                Log.w(TAG, "后台备份已停止，请检查 Root 授权")
                return Result.failure()
            }
            if (settings.mode == BackupMode.SHIZUKU && !shizukuShellHelper.hasShizukuPermission()) {
                Log.w(TAG, "Shizuku 服务未就绪或未授权，本次后台备份仅尝试可用内容")
            }
            if (settings.encryptionEnabled && settings.defaultPassphrase.isEmpty()) {
                Log.w(TAG, "后台备份已停止，请重新设置加密口令")
                return Result.failure()
            }

            if (!isBackupDirectoryReady(settings, settingsRepository, rootShellHelper)) {
                Log.w(TAG, "备份目录不可用，请检查存储挂载和目录授权")
                return Result.failure()
            }
            val scanResult = appScanner.scanInstalledApps(
                includeSystemApps = settings.includeSystemApps,
                rootAvailable = rootAvailable
            )
            val existingRecords = catalogStore.loadRecords(pruneMissing = true)
            val targetApps = selectTargetApps(scanResult.apps, existingRecords)
            if (targetApps.isEmpty()) {
                Log.i(TAG, "未发现待自动增量备份的应用，结束本次任务")
                return Result.success()
            }

            val nowMs = System.currentTimeMillis()
            val timeLabel = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(nowMs))
            val sessionId = "auto_$nowMs"
            val sessionLabel = if (forceRun) "一键增量备份 · $timeLabel" else "自动增量备份 · $timeLabel"
            val effectiveSettings = settings.copy(incrementalEnabled = true)
            val passphrase = if (settings.encryptionEnabled && settings.defaultPassphrase.isNotEmpty()) {
                settings.defaultPassphrase
            } else {
                null
            }

            val scheduler = DualTrackBackupScheduler(policy = BatchConcurrency(applicationContext, effectiveSettings))
            val result = withWorkerCancellationFlag(cancelFlagFile) {
                scheduler.execute(
                    apps = targetApps,
                    cancelCheck = { isStopped || cancelFlagFile.exists() },
                    onProgress = { snapshot ->
                        // 仅任务边界刷新通知，多个原生回调不再争抢同一通知栏。
                        if (snapshot.latestState == null && KeepAliveForegroundService.isRunning) {
                            val done = snapshot.completedKeys.size + snapshot.failedKeys.size
                            KeepAliveForegroundService.updateStatus(
                                applicationContext,
                                "后台增量备份 · 已完成 $done/${targetApps.size} · 运行中 ${snapshot.activeKeys.size}"
                            )
                        }
                    },
                    onItemFinished = { app, _, outcome ->
                        if (outcome.cancelled || isStopped) {
                            runCatching { cancelFlagFile.createNewFile() }
                        } else if (outcome.record == null) {
                            val safeReason = BackupFailureDetails.sanitizeFailureReason(outcome.error ?: "备份未完成")
                            try {
                                failureStore.upsert(
                                    BackupFailureRecord(
                                        appKey = app.appKey,
                                        packageName = app.packageName,
                                        appName = app.appName,
                                        userId = app.userId,
                                        userLabel = app.userLabel,
                                        sessionId = sessionId,
                                        sessionLabel = sessionLabel,
                                        createdAtEpochMs = System.currentTimeMillis(),
                                        backupMode = effectiveSettings.mode,
                                        reason = safeReason,
                                        possibleCause = BackupFailureDetails.possibleCauseForReason(safeReason)
                                    )
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                Log.w(TAG, "写入定时备份失败明细异常")
                            }
                        }
                    }
                ) { app, index, _, progress ->
                    pipelineRepository.backupSingleApp(
                        app = app,
                        index = index,
                        totalApps = targetApps.size,
                        settings = effectiveSettings,
                        effectivePassphrase = passphrase,
                        cancelFlagFile = cancelFlagFile,
                        completedPackages = emptySet(),
                        failedPackages = emptyMap(),
                        sessionId = sessionId,
                        sessionLabel = sessionLabel,
                        onStateUpdate = progress
                    )
                }
            }

            // 等待所有工作协程退出，部分成功或取消的批次绝不触发清理。
            currentCoroutineContext().ensureActive()
            val allCompleted = !result.cancelled && result.failedKeys.isEmpty() && result.completedKeys.size == targetApps.size
            if (!isStopped && allCompleted && shouldRunAutomaticRetention(forceRun)) {
                val maxRetained = settings.scheduleConfig.maxRetainedSnapshots.coerceAtLeast(1)
                currentCoroutineContext().ensureActive()
                if (!isStopped) {
                    pruneExpiredUnlockedSessions(
                        catalogStore = catalogStore,
                        maxRetainedSnapshots = maxRetained,
                        backupDirPath = settings.backupDirPath,
                        rootShellHelper = rootShellHelper,
                        rootAvailable = rootAvailable
                    )
                }
            } else if (!isStopped && allCompleted && forceRun) {
                // 一键备份是用户显式触发的创建操作，不能顺带清理同卷内来源不明的旧归档。
                Log.i(TAG, "一键增量备份完成，跳过自动留存清理以保护现有归档")
            }
            if (!isStopped && allCompleted) {
                if (!isStopped && File(settings.backupDirPath, BackupPipelineRepository.CDC_VAULT_DIR_NAME).isDirectory) {
                    currentCoroutineContext().ensureActive()
                    if (!isStopped) {
                        pipelineRepository.pruneCdcVault(
                            backupDirPath = settings.backupDirPath,
                            appOwnedDirectory = !rootAvailable &&
                                settings.backupDirPath == settingsRepository.defaultBackupDirPath()
                        )
                    }
                }
            }

            Log.i(
                TAG,
                "后台自动增量备份结束，成功 ${result.completedKeys.size}，失败 ${result.failedKeys.size}，总目标 ${targetApps.size}"
            )
            return if (!isStopped && allCompleted) {
                Result.success()
            } else {
                Result.failure()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.w(TAG, "后台自动增量备份异常: ${t.javaClass.simpleName}")
            return Result.failure()
        } finally {
            runCatching { cancelFlagFile.delete() }
            CrateBackupWidgetProvider.requestUpdate(applicationContext)
            KeepAliveForegroundService.updateStatus(
                applicationContext,
                KeepAliveForegroundService.DEFAULT_STATUS_TEXT
            )
        }
    }

    /**
     * 在 IO 协程中按归档管线的身份选择检查目标目录，每批仅执行一次。
     * @param settings 批次的目录、授权和运行模式快照。
     * @param repository 用于识别并创建应用默认目录的设置仓库。
     * @param rootShellHelper 在原生打包所用的挂载视图检查共享卷的 Root 助手。
     * @return 目录存在且当前写入身份具有所需权限时返回 `true`。权限异常由 Worker 报告，取消向上传播。
     */
    private suspend fun isBackupDirectoryReady(
        settings: BackupSettings,
        repository: SettingsRepository,
        rootShellHelper: RootShellHelper
    ): Boolean = withContext(Dispatchers.IO) {
        val directory = File(settings.backupDirPath)
        val treeUri = settings.backupDirTreeUri
        val isRootDirect = settings.mode == BackupMode.ROOT &&
            directory.absolutePath != repository.defaultBackupDirPath() &&
            RootStoragePathResolver.isRootManagedPath(settings.backupDirPath) &&
            (treeUri.isNullOrBlank() || RootStoragePathResolver.resolve(treeUri) == settings.backupDirPath)
        if (isRootDirect) {
            // 应用 UID 在部分外置卷只能看到目录名，用与打包相同的挂载视图检查访问权限。
            val path = RootShellHelper.quoteShellArg(settings.backupDirPath)
            rootShellHelper.execSu("test -d $path && test -r $path && test -w $path && test -x $path").isSuccess
        } else {
            directory.isDirectory && directory.canWrite()
        }
    }

    /**
     * 在独立 IO 协程感知 WorkManager 停止信号，让正在执行 JNI 或 Root 命令的任务及时看到取消标记。
     * 标记写入协程随批次退出，外层在所有子协程退出后再删除标记。
     * @param cancelFlagFile 本批独有的取消标记文件。
     * @param execute 执行并等待全部在途任务的结构化批处理。
     * @return 批次结果，协程取消向上传播，标记写入失败时保留协程取消行为。
     */
    private suspend fun <T> withWorkerCancellationFlag(
        cancelFlagFile: File,
        execute: suspend () -> T
    ): T = coroutineScope {
        val batchJob = coroutineContext[Job]
        // 先进入监听协程才启动工作线程，防止停止信号在 JNI 开始和监听启动之间丢失。
        val monitor = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                while (!isStopped) delay(100L)
            } finally {
                if (isStopped || batchJob?.isActive == false) {
                    runCatching { cancelFlagFile.createNewFile() }
                }
            }
        }
        try {
            execute()
        } finally {
            monitor.cancel()
        }
    }

    /**
     * 安全尝试将当前 Worker 提升为 `dataSync` 前台服务任务，以延长后台备份可运行时长。
     *
     * 在 Android 12+ 后台限制场景下可能抛出前台启动异常，此处安全捕获并降级为普通后台执行；
     * 若协程已被取消则继续向上传播 [CancellationException]。
     *
     * @param statusText 前台通知正文提示文案。
     */
    private suspend fun tryPromoteToForeground(statusText: String) {
        try {
            KeepAliveForegroundService.ensureNotificationChannel(applicationContext)
            val notification = NotificationCompat.Builder(
                applicationContext,
                KeepAliveForegroundService.CHANNEL_ID
            )
                .setSmallIcon(R.drawable.ic_stat_backup)
                .setContentTitle("正在执行后台增量备份")
                .setContentText(statusText)
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
            setForeground(
                ForegroundInfo(
                    WORKER_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "后台增量备份提升前台服务失败，降级为普通 Worker 执行: ${t.javaClass.simpleName}")
        }
    }

    /**
     * 等待前台备份及恢复退出后独占仓库，仅清理当前卷内的过期会话，保护其他卷、SAF 缓存和依赖基线。
     *
     * 仅在归档文件确认删除成功（或原本已不存在）后才移除目录索引记录，防止留下孤儿文件；
     * Root 托管路径统一委托 [RootShellHelper.deleteRootPath] 执行删除。
     *
     * @param catalogStore 归档目录索引存储。
     * @param maxRetainedSnapshots 允许保留的最新未锁定会话数量。
     * @param backupDirPath 当前备份根目录路径。
     * @param rootShellHelper Root 命令执行助手。
     * @param rootAvailable 当前任务是否具备可用 Root 权限。
     */
    private suspend fun pruneExpiredUnlockedSessions(
        catalogStore: ArchiveCatalogStore,
        maxRetainedSnapshots: Int,
        backupDirPath: String,
        rootShellHelper: RootShellHelper,
        rootAvailable: Boolean
    ) = ArchiveOperationGate.exclusive {
        val allRecords = catalogStore.loadRecords(pruneMissing = false)
        val directory = File(backupDirPath)
        val snapshots = File(directory, "${BackupPipelineRepository.CDC_VAULT_DIR_NAME}/snapshots")
        val local = allRecords.filter { record ->
            File(record.archivePath).parentFile == (if (record.isCdcSnapshot) snapshots else directory)
        }
        val toDelete = selectRecordsToPrune(local, maxRetainedSnapshots)
        for (record in toDelete) {
            currentCoroutineContext().ensureActive()
            if (isStopped) break
            // 子归档删除失败、跨卷引用或清理期间用户锁定时，必须保留当前基线。
            val latest = catalogStore.loadRecords(pruneMissing = false)
            if (latest.none { it.id == record.id && it.archivePath == record.archivePath && !it.isLocked } ||
                latest.any { it.parentArchiveId == record.id }
            ) continue
            currentCoroutineContext().ensureActive()
            if (isStopped) break

            val archiveDeleted = deleteManagedPath(
                path = record.archivePath,
                rootShellHelper = rootShellHelper,
                rootAvailable = rootAvailable
            )
            if (!archiveDeleted) {
                Log.w(TAG, "清理过期归档文件失败，已保留索引记录")
                continue
            }

            record.indexPath?.takeIf { it.isNotBlank() && File(it).parentFile == directory && it.endsWith(".index.json") }?.let { idxPath ->
                val idxDeleted = deleteManagedPath(
                    path = idxPath,
                    rootShellHelper = rootShellHelper,
                    rootAvailable = rootAvailable
                )
                if (!idxDeleted) {
                    Log.w(TAG, "清理过期归档索引文件失败")
                }
            }
            catalogStore.removeRecord(record.id)
        }
    }

    /**
     * 先用应用权限删除可见归档，再为已授权的 Root 托管路径检查特权删除。
     * 任一可挂起的 Root 操作取消时向上传播，访问异常时保留索引以便复核。
     *
     * @param path 待删除的绝对路径。
     * @param rootShellHelper Root 命令执行助手。
     * @param rootAvailable 当前任务是否已确认具备 Root 权限。
     * @return 文件已确认删除或原本不存在时返回 `true`；删除失败或权限不足时返回 `false`。
     */
    private suspend fun deleteManagedPath(
        path: String,
        rootShellHelper: RootShellHelper,
        rootAvailable: Boolean
    ): Boolean {
        val file = File(path)
        return try {
            if (file.delete()) {
                true
            } else if (rootAvailable && RootStoragePathResolver.isRootManagedPath(path)) {
                // 外置卷的应用视图可能隐藏真实文件，需在 Root 视图确认删除结果。
                rootShellHelper.deleteRootPath(path)
            } else {
                // 普通模式也可使用 /storage 下的应用专属目录，未知状态时保留索引。
                Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "删除归档文件异常: ${error.javaClass.simpleName}")
            false
        }
    }

    companion object {
        private const val TAG = "CrateBackup.AutoWorker"
        private const val CATALOG_FILE_NAME = "cratebackup_catalog.json"
        /** 与前台备份共享的失败明细索引文件名。 */
        private const val FAILURES_FILE_NAME = "cratebackup_failures.json"
        /** WorkManager 前台通知独立 ID，避免与 [KeepAliveForegroundService.NOTIFICATION_ID] 冲突。 */
        private const val WORKER_NOTIFICATION_ID = 4104

        /**
         * 判断成功的一键备份是否可以运行自动留存删除。
         *
         * 一键操作仅代表用户要求创建备份，当前记录模型无法区分旧手动归档和自动归档，因此必须跳过会话删除。
         * @param forceRun 是否为绕过定时条件的一键手动触发。
         * @return 自动定时任务返回 `true`，一键手动触发返回 `false`。
         */
        internal fun shouldRunAutomaticRetention(forceRun: Boolean): Boolean = !forceRun

        /**
         * 判断本地小时（24 小时制 `0..23`）是否处于夜间静默窗口 `00:00..05:59`（含 `0` 点至 `5` 点整小时段，不含 `6` 点及以后）。
         *
         * @param hourOfDay 本地小时数（0..23）。
         * @return 处于夜间窗口返回 `true`，否则返回 `false`。
         */
        fun isNightHour(hourOfDay: Int): Boolean {
            return hourOfDay in 0..5
        }

        /**
         * 选择本次自动增量备份的目标应用列表：
         * 优先匹配历史已备份过的 `userId:packageName` 或包名；若仓库尚无历史记录，则回退为全部已安装第三方用户应用。
         *
         * @param installedApps 当前设备扫描到的全部可备份应用。
         * @param existingRecords 仓库中已存在的历史归档记录。
         * @return 待执行增量备份的应用列表。
         */
        fun selectTargetApps(
            installedApps: List<AppItem>,
            existingRecords: List<ArchiveRecord>
        ): List<AppItem> {
            if (installedApps.isEmpty()) return emptyList()
            if (existingRecords.isNotEmpty()) {
                val backedUpKeys = existingRecords.mapTo(HashSet()) { "${it.userId}:${it.packageName}" }
                val backedUpPackages = existingRecords.mapTo(HashSet()) { it.packageName }
                val matched = installedApps.filter { app ->
                    app.appKey in backedUpKeys || app.packageName in backedUpPackages
                }
                if (matched.isNotEmpty()) {
                    return matched
                }
            }
            return installedApps.filter { !it.isSystemApp }
        }

        /**
         * 计算应当被保留策略清理的超期**未锁定**归档记录列表。
         *
         * 规则：
         * - 所有 `isLocked == true` 的记录受永久保护，绝不会出现在待删除列表中；
         * - 未锁定记录按会话（`sessionId`，兼容空值时回退 `id`）分组，并按会话最新时间戳降序排列；
         * - 先保留最新会话与锁定记录，再递归保护它们依赖的全部父归档，索引有歧义时放弃本次清理。
         *
         * @param records 当前仓库全部归档记录。
         * @param maxRetainedSnapshots 允许保留的最新未锁定会话份数。
         * @return 应当删除的旧未锁定 [ArchiveRecord] 列表。
         */
        fun selectRecordsToPrune(
            records: List<ArchiveRecord>,
            maxRetainedSnapshots: Int
        ): List<ArchiveRecord> {
            val safeLimit = maxRetainedSnapshots.coerceAtLeast(1)
            val unlocked = records.filter { !it.isLocked }
            if (unlocked.isEmpty()) return emptyList()

            val sessionsNewestFirst = unlocked
                .groupBy { it.sessionId.ifBlank { it.id } }
                .entries
                .sortedByDescending { (_, group) ->
                    group.maxOfOrNull { it.createdAtEpochMs } ?: 0L
                }

            if (sessionsNewestFirst.size <= safeLimit) {
                return emptyList()
            }

            val byId = records.associateBy { it.id }
            if (byId.size != records.size) return emptyList()
            val candidates = sessionsNewestFirst.drop(safeLimit).flatMap { it.value }
            val candidateIds = candidates.mapTo(HashSet()) { it.id }
            val keptIds = HashSet<String>()
            for (record in records) {
                if (record.id in candidateIds) continue
                var current = record
                while (keptIds.add(current.id)) {
                    val parent = current.parentArchiveId
                    if (parent.isNullOrBlank()) {
                        if (current.isIncremental) return emptyList()
                        break
                    }
                    current = byId[parent] ?: return emptyList()
                }
            }
            return candidates.filterNot { it.id in keptIds }
        }
    }
}
