package io.cratebackup.app.worker

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import io.cratebackup.app.domain.ScheduleBackupConfig
import java.util.concurrent.TimeUnit

/**
 * 定时自动增量备份任务调度管理器。
 *
 * 封装 `WorkManager` 周期任务与一次性即时任务的注册、更新与取消逻辑：
 * - 根据 [ScheduleBackupConfig] 动态组装充电与非计量网络（Wi-Fi）约束条件；
 * - 使用唯一任务名 [UNIQUE_WORK_NAME] 确保全局仅保留一份周期调度策略；
 * - 提供 [enqueueOneTimeIncrementalNow] 供桌面小组件「一键增量备份」按钮直接触发。
 *
 * @property context 应用上下文。
 */
class ScheduleBackupManager(private val context: Context) {

    /**
     * 按最新定时备份配置注册、更新或取消周期性自动增量备份任务。
     *
     * 当 `config.enabled` 为 `false` 时立即取消既有周期任务；
     * 为 `true` 时使用 [ExistingPeriodicWorkPolicy.UPDATE] 就地更新约束与周期。
     *
     * @param config 用户保存的定时备份策略配置。
     */
    fun applySchedule(config: ScheduleBackupConfig) {
        runCatching {
            val workManager = WorkManager.getInstance(context.applicationContext)
            if (!config.enabled) {
                workManager.cancelUniqueWork(UNIQUE_WORK_NAME)
                return
            }

            val constraints = buildConstraints(config)
            val request = PeriodicWorkRequestBuilder<ScheduledBackupWorker>(
                repeatInterval = DEFAULT_REPEAT_INTERVAL_HOURS,
                repeatIntervalTimeUnit = TimeUnit.HOURS,
                flexTimeInterval = DEFAULT_FLEX_INTERVAL_HOURS,
                flexTimeIntervalUnit = TimeUnit.HOURS
            )
                .setConstraints(constraints)
                .addTag(WORK_TAG)
                .build()

            workManager.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }.onFailure { err ->
            Log.w(TAG, "更新定时备份调度失败: ${err.javaClass.simpleName}")
        }
    }

    /**
     * 取消当前已注册的周期性自动增量备份任务。
     */
    fun cancelSchedule() {
        runCatching {
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork(UNIQUE_WORK_NAME)
        }.onFailure { err ->
            Log.w(TAG, "取消定时备份任务失败: ${err.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "CrateBackup.Schedule"
        private const val WORK_TAG = "cratebackup_scheduled_incremental"
        private const val DEFAULT_REPEAT_INTERVAL_HOURS = 24L
        private const val DEFAULT_FLEX_INTERVAL_HOURS = 2L

        /**
         * 周期性自动增量备份的全局唯一 WorkManager 任务名称。
         */
        const val UNIQUE_WORK_NAME = "cratebackup_auto_incremental"

        /**
         * 桌面小组件一键即时增量备份的唯一一次性任务名称。
         */
        const val UNIQUE_ONE_TIME_WORK_NAME = "cratebackup_quick_incremental_now"

        /**
         * Worker 输入参数键名：为 `true` 时跳过开关与夜间时段（00:00..06:00）限制立即执行。
         */
        const val INPUT_FORCE_RUN = "input_force_run"

        /**
         * 根据定时配置构建 WorkManager 执行约束（充电状态、非计量网络与存储空间保护）。
         *
         * @param config 定时备份策略配置。
         * @return 构建完成的 [Constraints]。
         */
        fun buildConstraints(config: ScheduleBackupConfig): Constraints {
            return Constraints.Builder()
                .setRequiresCharging(config.requireCharging)
                .setRequiredNetworkType(
                    if (config.requireWifi) NetworkType.UNMETERED else NetworkType.NOT_REQUIRED
                )
                .setRequiresStorageNotLow(true)
                .build()
        }

        /**
         * 立即入队一次强制执行的后台增量备份任务（供桌面小组件「一键增量备份」按钮调用）。
         *
         * 使用 [ExistingWorkPolicy.KEEP] 避免短时间内重复点击产生并发任务。
         *
         * @param context 应用上下文。
         */
        fun enqueueOneTimeIncrementalNow(context: Context) {
            runCatching {
                val request = OneTimeWorkRequestBuilder<ScheduledBackupWorker>()
                    .setInputData(workDataOf(INPUT_FORCE_RUN to true))
                    .addTag(WORK_TAG)
                    .build()

                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniqueWork(
                        UNIQUE_ONE_TIME_WORK_NAME,
                        ExistingWorkPolicy.KEEP,
                        request
                    )
            }.onFailure { err ->
                Log.w(TAG, "入队一键增量备份任务失败: ${err.javaClass.simpleName}")
            }
        }
    }
}
