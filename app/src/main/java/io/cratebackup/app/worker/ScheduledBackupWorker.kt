package io.cratebackup.app.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.cratebackup.app.data.ArchiveCatalogStore
import io.cratebackup.app.data.BackupFailureStore
import io.cratebackup.app.data.BackupPipelineRepository
import io.cratebackup.app.data.InstalledAppScanner
import io.cratebackup.app.data.RootShellHelper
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
import kotlinx.coroutines.flow.first

/**
 * 定时自动增量备份与版本保留清理后台 Worker。
 *
 * 完整执行链路：
 * 1. 校验触发条件：若非强制执行（[ScheduleBackupManager.INPUT_FORCE_RUN]），则检查定时开关与夜间时段（`00:00..06:00`）；
 * 2. 确定目标应用集合：优先对历史已备份应用执行增量更新，若仓库为空则备份全部第三方用户应用；
 * 3. 调用 [BackupPipelineRepository] 逐个执行增量打包；
 * 4. 执行版本保留清理：仅保留最新 `maxRetainedSnapshots` 份**未锁定**（`!record.isLocked`）会话，
 *    自动清理超期未锁定归档，**严禁删除任何已锁定快照**；若存在 CDC 去重仓则同步调用 `nativeCdcPruneVault` 回收孤立数据块；
 * 5. 在 `finally` 中释放临时取消标记、刷新桌面小组件统计并恢复后台守护通知文案。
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
     * @return 成功或条件不满足跳过均返回 [Result.success]，发生可恢复异常时记录日志并安全退出。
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
                Log.i(TAG, "当前本地时间 ${currentHour}h 不在夜间时段 (00:00..06:00)，跳过本次自动备份")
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

        try {
            val rootAvailable = settings.mode == BackupMode.ROOT && rootShellHelper.isRootAvailable()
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

            targetApps.forEachIndexed { idx, app ->
                if (isStopped) {
                    runCatching { cancelFlagFile.createNewFile() }
                    return@forEachIndexed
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
                } else if (!outcome.cancelled && !outcome.error.isNullOrBlank()) {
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

            // 执行版本保留策略：仅清理超出上限的未锁定旧会话，所有已锁定快照永不删除
            val maxRetained = settings.scheduleConfig.maxRetainedSnapshots.coerceAtLeast(1)
            pruneExpiredUnlockedSessions(
                catalogStore = catalogStore,
                maxRetainedSnapshots = maxRetained,
                backupDirPath = settings.backupDirPath
            )

            val failedSummary = BackupFailureDetails.buildFailureSummaryText(failedNames)
            val summarySuffix = if (failedSummary.isNotEmpty()) "（$failedSummary）" else ""
            Log.i(
                TAG,
                "后台自动增量备份完成：成功=${completed.size}，失败=${failed.size}，总目标=${targetApps.size}$summarySuffix"
            )
            return Result.success()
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
     * 按版本保留上限清理超期的**未锁定**历史会话归档，并在存在 CDC 去重仓时执行孤立数据块 GC。
     *
     * @param catalogStore 归档目录索引存储。
     * @param maxRetainedSnapshots 允许保留的最新未锁定会话数量。
     * @param backupDirPath 当前备份根目录路径。
     */
    private suspend fun pruneExpiredUnlockedSessions(
        catalogStore: ArchiveCatalogStore,
        maxRetainedSnapshots: Int,
        backupDirPath: String
    ) {
        val allRecords = catalogStore.loadRecords(pruneMissing = true)
        val toDelete = selectRecordsToPrune(allRecords, maxRetainedSnapshots)
        for (record in toDelete) {
            if (record.isLocked) continue
            runCatching {
                val archiveFile = File(record.archivePath)
                if (archiveFile.exists()) {
                    archiveFile.delete()
                }
                record.indexPath?.takeIf { it.isNotBlank() }?.let { idxPath ->
                    val idxFile = File(idxPath)
                    if (idxFile.exists()) {
                        idxFile.delete()
                    }
                }
            }
            catalogStore.removeRecord(record.id)
        }

        // 若本地存在 FastCDC 块级去重仓，则通知 Rust 引擎回收不再被任何剩余快照引用的孤立块
        val cdcVaultDir = File(backupDirPath, CDC_VAULT_DIR_NAME)
        if (cdcVaultDir.exists() && cdcVaultDir.isDirectory && RustBackupBridge.isNativeLoaded) {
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

    companion object {
        private const val TAG = "CrateBackup.AutoWorker"
        private const val CATALOG_FILE_NAME = "cratebackup_catalog.json"
        /** 与前台备份共享的失败明细索引文件名。 */
        private const val FAILURES_FILE_NAME = "cratebackup_failures.json"
        private const val CDC_VAULT_DIR_NAME = "cdc_vault"

        /**
         * 判断本地小时（24 小时制 `0..23`）是否处于夜间静默窗口 `00:00..06:00`（含 0 点，不含 6 点整之后）。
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
         * - 保留最新的 `maxRetainedSnapshots` 个未锁定会话，返回其余更旧未锁定会话中的全部记录。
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

            return sessionsNewestFirst
                .drop(safeLimit)
                .flatMap { it.value }
        }
    }
}
