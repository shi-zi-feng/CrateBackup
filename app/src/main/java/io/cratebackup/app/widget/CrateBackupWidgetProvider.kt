package io.cratebackup.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.RemoteViews
import io.cratebackup.app.MainActivity
import io.cratebackup.app.R
import io.cratebackup.app.data.ArchiveCatalogStore
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.worker.ScheduleBackupManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * CrateBackup 桌面小组件提供器。
 *
 * 仅向桌面启动器暴露标准的 `APPWIDGET_UPDATE` 回调，避免外部应用伪造刷新或强行触发备份：
 * - 点击小组件主体区域直接打开 [MainActivity]；
 * - 点击「一键增量备份」通过受保护的 [InternalActionReceiver]（`exported="false"`）触发 [ACTION_QUICK_BACKUP]，
 *   调用 [ScheduleBackupManager.enqueueOneTimeIncrementalNow] 启动后台增量备份；
 * - 归档索引读取统一通过 `goAsync()` 投递到后台单线程执行器，避免阻塞主线程引发 ANR。
 */
class CrateBackupWidgetProvider : AppWidgetProvider() {

    /**
     * 系统周期性刷新或新添加桌面小组件时回调，异步读取仓库统计并渲染最新摘要。
     *
     * @param context 应用上下文。
     * @param appWidgetManager 桌面小组件管理器。
     * @param appWidgetIds 当前需要刷新的小组件实例 ID 数组。
     */
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        updateWidgetsAsync(
            context = context,
            appWidgetManager = appWidgetManager,
            appWidgetIds = appWidgetIds,
            statusOverride = null,
            pendingResult = goAsync()
        )
    }

    /**
     * 小组件内部控制广播接收器（在清单中声明为 `android:exported="false"`）。
     *
     * 仅允许本应用自身发送的刷新请求以及本应用签发的 [PendingIntent] 触发一键增量备份，
     * 阻止外部应用绕过定时策略强行启动备份或伪造小组件状态文字。
     */
    class InternalActionReceiver : BroadcastReceiver() {

        /**
         * 在后台执行器中处理内部一键备份或统计刷新指令，并通过 `goAsync()` 延长广播生命周期。
         *
         * @param context 广播上下文。
         * @param intent 内部控制意图。
         */
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            if (action != ACTION_QUICK_BACKUP && action != ACTION_REFRESH_WIDGET) return

            val appContext = context.applicationContext
            val statusOverride = if (action == ACTION_QUICK_BACKUP) {
                STATUS_RUNNING_INCREMENTAL
            } else {
                intent.getStringExtra(EXTRA_STATUS_OVERRIDE)
            }
            val pendingResult = goAsync()
            runWidgetTask(pendingResult) {
                runCatching {
                    if (action == ACTION_QUICK_BACKUP) {
                        ScheduleBackupManager.enqueueOneTimeIncrementalNow(appContext)
                    }
                    val manager = AppWidgetManager.getInstance(appContext)
                    val ids = manager.getAppWidgetIds(
                        ComponentName(appContext, CrateBackupWidgetProvider::class.java)
                    )
                    updateWidgetsBlocking(
                        context = appContext,
                        appWidgetManager = manager,
                        appWidgetIds = ids,
                        statusOverride = statusOverride
                    )
                }.onFailure { err ->
                    val label = if (action == ACTION_QUICK_BACKUP) "桌面小组件触发一键增量备份失败" else "刷新桌面小组件失败"
                    Log.w(TAG, "$label: ${err.javaClass.simpleName}")
                }
            }
        }
    }

    companion object {
        private const val TAG = "CrateBackup.Widget"
        private const val CATALOG_FILE_NAME = "cratebackup_catalog.json"
        private const val REQUEST_CODE_OPEN_APP = 5101
        private const val REQUEST_CODE_QUICK_BACKUP = 5102

        /** 专用于小组件后台索引读取与 IPC 刷新的单线程守护执行器，避免阻塞主线程。 */
        private val widgetExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "CrateBackup-Widget").apply { isDaemon = true }
        }

        /**
         * 小组件「一键增量备份」按钮触发的内部广播动作名。
         */
        const val ACTION_QUICK_BACKUP = "io.cratebackup.app.widget.ACTION_QUICK_BACKUP"

        /**
         * 主动请求刷新桌面小组件统计数据的内部广播动作名。
         */
        const val ACTION_REFRESH_WIDGET = "io.cratebackup.app.widget.ACTION_REFRESH_WIDGET"

        /**
         * 可选临时状态覆盖文本键名（例如 `"正在后台增量备份..."`）。
         */
        const val EXTRA_STATUS_OVERRIDE = "extra_status_override"

        /**
         * 点击一键备份后立即展示的过渡状态文案。
         */
        const val STATUS_RUNNING_INCREMENTAL = "正在后台增量备份..."

        /**
         * 请求刷新当前桌面上全部 CrateBackup 小组件实例。
         *
         * 仅投递给 `exported="false"` 的 [InternalActionReceiver]，供 ViewModel 与后台 `ScheduledBackupWorker` 调用。
         *
         * @param context 应用上下文。
         * @param statusOverride 可选临时状态文案；为 `null` 时展示仓库真实最近备份时间。
         */
        fun requestUpdate(context: Context, statusOverride: String? = null) {
            runCatching {
                val appContext = context.applicationContext
                val intent = Intent(appContext, InternalActionReceiver::class.java).apply {
                    action = ACTION_REFRESH_WIDGET
                    if (!statusOverride.isNullOrBlank()) {
                        putExtra(EXTRA_STATUS_OVERRIDE, statusOverride)
                    }
                }
                appContext.sendBroadcast(intent)
            }.onFailure { err ->
                Log.w(TAG, "发送桌面小组件刷新广播失败: ${err.javaClass.simpleName}")
            }
        }

        /**
         * 将小组件刷新任务异步投递到 [widgetExecutor]，完成后安全结束 `goAsync()` 句柄。
         *
         * @param context 应用上下文。
         * @param appWidgetManager 桌面小组件管理器。
         * @param appWidgetIds 待更新的小组件 ID 数组。
         * @param statusOverride 可选顶部状态覆盖文案。
         * @param pendingResult 来自 `BroadcastReceiver.goAsync()` 的异步结果句柄；可空以兼容直接调用。
         */
        private fun updateWidgetsAsync(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetIds: IntArray,
            statusOverride: String?,
            pendingResult: BroadcastReceiver.PendingResult?
        ) {
            val appContext = context.applicationContext
            val idsCopy = appWidgetIds.copyOf()
            runWidgetTask(pendingResult) {
                runCatching {
                    updateWidgetsBlocking(
                        context = appContext,
                        appWidgetManager = appWidgetManager,
                        appWidgetIds = idsCopy,
                        statusOverride = statusOverride
                    )
                }.onFailure { err ->
                    Log.w(TAG, "异步更新桌面小组件失败: ${err.javaClass.simpleName}")
                }
            }
        }

        /**
         * 在守护执行器上运行小组件任务，若提交失败则兜底结束 [pendingResult] 避免广播超时。
         *
         * @param pendingResult 可选广播异步句柄。
         * @param block 需要在后台线程执行的小组件逻辑。
         */
        private fun runWidgetTask(
            pendingResult: BroadcastReceiver.PendingResult?,
            block: () -> Unit
        ) {
            try {
                widgetExecutor.execute {
                    try {
                        block()
                    } finally {
                        pendingResult?.finish()
                    }
                }
            } catch (err: Throwable) {
                pendingResult?.finish()
                Log.w(TAG, "投递桌面小组件后台任务失败: ${err.javaClass.simpleName}")
            }
        }

        /**
         * 读取归档索引并渲染所有指定小组件实例的 [RemoteViews]（仅限后台线程调用）。
         *
         * @param context 应用上下文。
         * @param appWidgetManager 桌面小组件管理器。
         * @param appWidgetIds 待更新的小组件 ID 数组。
         * @param statusOverride 可选顶部状态覆盖文案。
         */
        private fun updateWidgetsBlocking(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetIds: IntArray,
            statusOverride: String?
        ) {
            if (appWidgetIds.isEmpty()) return

            val records = loadCatalogSnapshot(context)
            val totalCount = records.size
            val totalBytes = records.sumOf { it.archiveSizeBytes.coerceAtLeast(0L) }
            val latestEpochMs = records.maxOfOrNull { it.createdAtEpochMs } ?: 0L

            val lastBackupLine = if (!statusOverride.isNullOrBlank()) {
                statusOverride
            } else if (latestEpochMs > 0L) {
                "上次备份：${formatTimestamp(latestEpochMs)}"
            } else {
                "上次备份：暂无记录"
            }
            val statsLine = "已保护 $totalCount 个归档 · ${formatBytes(totalBytes)}"

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openAppPendingIntent = PendingIntent.getActivity(
                context,
                REQUEST_CODE_OPEN_APP,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            // 由本应用签发的 PendingIntent 可安全唤醒 exported="false" 的内部接收器，同时隔绝外部伪造广播。
            val quickBackupIntent = Intent(context, InternalActionReceiver::class.java).apply {
                action = ACTION_QUICK_BACKUP
            }
            val quickBackupPendingIntent = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE_QUICK_BACKUP,
                quickBackupIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            for (widgetId in appWidgetIds) {
                val views = RemoteViews(context.packageName, R.layout.widget_cratebackup).apply {
                    setTextViewText(R.id.widget_last_backup_text, lastBackupLine)
                    setTextViewText(R.id.widget_stats_text, statsLine)
                    setOnClickPendingIntent(R.id.widget_root, openAppPendingIntent)
                    setOnClickPendingIntent(R.id.widget_btn_backup, quickBackupPendingIntent)
                }
                appWidgetManager.updateAppWidget(widgetId, views)
            }
        }

        /**
         * 显式按 UTF-8 读取本地归档目录索引快照，仅统计磁盘仍存在的有效归档。
         *
         * @param context 应用上下文。
         * @return 有效的归档记录列表；读取失败时安全返回空列表。
         */
        private fun loadCatalogSnapshot(context: Context): List<ArchiveRecord> {
            return runCatching {
                val catalogFile = File(context.filesDir, CATALOG_FILE_NAME)
                if (!catalogFile.exists() || !catalogFile.isFile) return emptyList()
                val raw = catalogFile.readText(Charsets.UTF_8)
                if (raw.isBlank()) return emptyList()
                ArchiveCatalogStore.parseRecordsJson(raw)
                    .filter { File(it.archivePath).exists() }
            }.getOrDefault(emptyList())
        }

        /**
         * 将毫秒时间戳格式化为简洁的本地时间文案（`MM-dd HH:mm`）。
         *
         * @param epochMs 毫秒时间戳。
         * @return 格式化后的时间文本。
         */
        private fun formatTimestamp(epochMs: Long): String {
            return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
        }

        /**
         * 将字节数格式化为易读的存储容量单位字符串。
         *
         * @param bytes 字节数。
         * @return 格式化后的容量文本（如 `"128.4 MB"`）。
         */
        private fun formatBytes(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            return when {
                safe >= 1024L * 1024L * 1024L -> String.format(
                    Locale.US,
                    "%.2f GB",
                    safe / (1024.0 * 1024.0 * 1024.0)
                )

                safe >= 1024L * 1024L -> String.format(
                    Locale.US,
                    "%.1f MB",
                    safe / (1024.0 * 1024.0)
                )

                safe >= 1024L -> String.format(
                    Locale.US,
                    "%.1f KB",
                    safe / 1024.0
                )

                else -> "$safe B"
            }
        }
    }
}
