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
import io.cratebackup.app.data.BackupDirectoryAccess
import io.cratebackup.app.data.BackupFailureStore
import io.cratebackup.app.data.BackupPipelineRepository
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
import io.cratebackup.app.nativebridge.DefaultRustNativeEngine
import io.cratebackup.app.nativebridge.RustBackupBridge
import io.cratebackup.app.service.KeepAliveForegroundService
import io.cratebackup.app.widget.CrateBackupWidgetProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * 定时自动增量备份与版本保留清理后台 Worker。
 *
 * 完整执行链路：
 * 1. 校验触发条件：若非强制执行（[ScheduleBackupManager.INPUT_FORCE_RUN]），则检查定时开关与夜间时段（`00:00..05:59`）；
 * 2. 尝试通过 [setForeground] 提升为 `dataSync` 前台任务以绕过 WorkManager 10 分钟限制（Android 12+ 后台受限时安全降级）；
 * 3. 确定目标应用集合：优先对历史已备份应用执行增量更新，若仓库为空则备份全部第三方用户应用；
 * 4. 确认 Root 与加密凭据可用后，由 [BackupPipelineRepository] 逐个执行增量打包；
 * 5. 全部目标完成才允许清理，保护锁定记录及所有保留版本依赖的增量链；
 *    若存在 CDC 去重仓则同步调用 `nativeCdcPruneVault` 回收孤立数据块；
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
     * @return 缺少 Root 或加密凭据时返回 [Result.failure]，条件不满足时跳过，取消时传播取消异常。
     */
    override suspend fun doWork(): Result {
        val forceRun = inputData.getBoolean(ScheduleBackupManager.INPUT_FORCE_RUN, false)
        val settingsRepository = SettingsRepository(applicationContext)
        val settings = runCatching { settingsRepository.settingsFlow.first() }.getOrNull()
            ?: return Result.success()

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
            nativeLibraryDir = applicationContext.applicationInfo.nativeLibraryDir?.let(::File)
        )

        val cancelFlagFile = File(
            applicationContext.cacheDir,
            "cancel_scheduled_${System.currentTimeMillis()}.flag"
        )

        CrateBackupWidgetProvider.requestUpdate(
            applicationContext,
            statusOverride = CrateBackupWidgetProvider.STATUS_RUNNING_INCREMENTAL
        )
        KeepAliveForegroundService.updateStatus(applicationContext, "正在执行后台自动增量备份...")
        tryPromoteToForeground("正在准备后台自动增量备份...")

        try {
            val rootAvailable = settings.mode == BackupMode.ROOT && rootShellHelper.isRootAvailable()
            // ColorOS 可能在任务排队期间回收授权；此时不能继续生成缺失私有数据的备份。
            if (!rootAvailable) {
                Log.w(TAG, "后台备份已停止，请检查 Root 授权")
                return Result.failure()
            }
            if (settings.encryptionEnabled && settings.defaultPassphrase.isEmpty()) {
                Log.w(TAG, "后台备份已停止，请重新设置加密口令")
                return Result.failure()
            }

            if (!BackupDirectoryAccess.ready(applicationContext, rootShellHelper, settings)) {
                Log.w(TAG, BackupDirectoryAccess.UNAVAILABLE)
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

            val completed = LinkedHashSet<String>()
            val failed = LinkedHashMap<String, String>()
            val failedNames = ArrayList<String>()

            for ((idx, app) in targetApps.withIndex()) {
                if (isStopped) {
                    runCatching { cancelFlagFile.createNewFile() }
                    Log.i(TAG, "后台自动增量备份收到停止信号，提前终止于 ${idx + 1}/${targetApps.size}")
                    break
                }
                val outcome = pipelineRepository.backupSingleApp(
                    app = app,
                    index = idx + 1,
                    totalApps = targetApps.size,
                    settings = effectiveSettings,
                    effectivePassphrase = passphrase,
                    cancelFlagFile = cancelFlagFile,
                    completedPackages = completed.toSet(),
                    failedPackages = failed.toMap(),
                    sessionId = sessionId,
                    sessionLabel = sessionLabel,
                    onStateUpdate = { state ->
                        if (KeepAliveForegroundService.isRunning && state.statusMessage.isNotBlank()) {
                            KeepAliveForegroundService.updateStatus(
                                applicationContext,
                                "后台增量备份 (${idx + 1}/${targetApps.size})：${app.appName}"
                            )
                        }
                    }
                )
                if (outcome.record != null) {
                    completed.add(app.appKey)
                } else if (outcome.cancelled || isStopped) {
                    runCatching { cancelFlagFile.createNewFile() }
                    break
                } else if (!outcome.error.isNullOrBlank()) {
                    val safeReason = BackupFailureDetails.sanitizeFailureReason(outcome.error)
                    failed[app.appKey] = safeReason
                    failedNames.add(app.appName)
                    // 将单应用失败记录持久化到本地索引，写入异常仅记录日志而不中断后续应用的备份。
                    runCatching {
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
                    }.onFailure { err ->
                        Log.w(TAG, "写入定时备份失败明细异常: ${err.javaClass.simpleName}")
                    }
                }
            }

            // 部分成功的会话不能替代上一次完整会话，尤其不能触发过期基线删除。
            if (!isStopped && failed.isEmpty() && completed.size == targetApps.size) {
                val maxRetained = settings.scheduleConfig.maxRetainedSnapshots.coerceAtLeast(1)
                pruneExpiredUnlockedSessions(
                    catalogStore = catalogStore,
                    maxRetainedSnapshots = maxRetained,
                    backupDirPath = settings.backupDirPath,
                    rootShellHelper = rootShellHelper,
                    rootAvailable = rootAvailable
                )
            }

            val failedSummary = BackupFailureDetails.buildFailureSummaryText(failedNames)
            val summarySuffix = if (failedSummary.isNotEmpty()) "（$failedSummary）" else ""
            Log.i(
                TAG,
                "后台自动增量备份结束：已停止=$isStopped，成功=${completed.size}，失败=${failed.size}，总目标=${targetApps.size}$summarySuffix"
            )
            return Result.success()
        } catch (ce: CancellationException) {
            runCatching { cancelFlagFile.createNewFile() }
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "后台自动增量备份异常: ${t.javaClass.simpleName}")
            return Result.success()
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
     * 按版本保留上限清理超期的**未锁定**历史会话归档，并在存在 CDC 去重仓时执行孤立数据块 GC。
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
    ) {
        val allRecords = catalogStore.loadRecords(pruneMissing = true)
        val toDelete = selectRecordsToPrune(allRecords, maxRetainedSnapshots)
        for (record in toDelete) {
            if (isStopped) break
            if (record.isLocked) continue

            val archiveDeleted = deleteManagedPath(
                path = record.archivePath,
                rootShellHelper = rootShellHelper,
                rootAvailable = rootAvailable
            )
            if (!archiveDeleted) {
                Log.w(TAG, "清理过期归档文件失败，保留索引记录避免产生孤儿文件: id=${record.id}")
                continue
            }

            record.indexPath?.takeIf { it.isNotBlank() }?.let { idxPath ->
                val idxDeleted = deleteManagedPath(
                    path = idxPath,
                    rootShellHelper = rootShellHelper,
                    rootAvailable = rootAvailable
                )
                if (!idxDeleted) {
                    Log.w(TAG, "清理过期归档索引文件失败: id=${record.id}")
                }
            }
            catalogStore.removeRecord(record.id)
        }

        // 若本地存在 FastCDC 块级去重仓，则通知 Rust 引擎回收不再被任何剩余快照引用的孤立块。
        val cdcVaultDir = File(backupDirPath, CDC_VAULT_DIR_NAME)
        if (!isStopped && cdcVaultDir.exists() && cdcVaultDir.isDirectory && RustBackupBridge.isNativeLoaded) {
            val remainingRecords = catalogStore.loadRecords(pruneMissing = true)
            val keepSnapshotPaths = remainingRecords
                .filter { it.isCdcSnapshot && File(it.archivePath).exists() }
                .map { it.archivePath }
                .distinct()
                .toTypedArray()

            runCatching {
                RustBackupBridge.nativeCdcPruneVault(cdcVaultDir.absolutePath, keepSnapshotPaths)
            }.onFailure { err ->
                Log.w(TAG, "清理 CDC 去重仓孤立块失败: ${err.javaClass.simpleName}")
            }
        }
    }

    /**
     * 安全删除普通本地路径或 Root 托管外置卷路径。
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
        if (RootStoragePathResolver.isRootManagedPath(path)) {
            if (!rootAvailable) {
                Log.w(TAG, "缺乏 Root 权限，跳过删除受管路径")
                return false
            }
            return runCatching { rootShellHelper.deleteRootPath(path) }
                .onFailure { err ->
                    Log.w(TAG, "Root 删除受管路径异常: ${err.javaClass.simpleName}")
                }
                .getOrDefault(false)
        }
        return runCatching {
            val file = File(path)
            !file.exists() || file.delete()
        }.onFailure { err ->
            Log.w(TAG, "删除本地文件异常: ${err.javaClass.simpleName}")
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "CrateBackup.AutoWorker"
        private const val CATALOG_FILE_NAME = "cratebackup_catalog.json"
        /** 与前台备份共享的失败明细索引文件名。 */
        private const val FAILURES_FILE_NAME = "cratebackup_failures.json"
        private const val CDC_VAULT_DIR_NAME = "cdc_vault"
        /** WorkManager 前台通知独立 ID，避免与 [KeepAliveForegroundService.NOTIFICATION_ID] 冲突。 */
        private const val WORKER_NOTIFICATION_ID = 4104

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
