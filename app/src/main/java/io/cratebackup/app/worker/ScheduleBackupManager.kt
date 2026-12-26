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
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * 定时自动增量备份任务调度管理器。
 *
 * 封装 `WorkManager` 周期任务与一次性即时任务的注册、更新与取消逻辑：
 * - 根据 [ScheduleBackupConfig] 动态组装充电与非计量网络（Wi-Fi）约束条件；
 * - 根据用户配置的目标执行时间（[ScheduleBackupConfig.scheduledHour] / [ScheduleBackupConfig.scheduledMinute]）
 *   计算跨天初始延迟并按 24 小时周期调度；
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
     * 为 `true` 时重新计算到下一次目标时刻的初始延迟，并使用
     * [ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE] 重新入队，确保修改执行时间后立即按新时刻生效。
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
            val initialDelayMs = calculateInitialDelayMillis(
                targetHour = config.scheduledHour,
                targetMinute = config.scheduledMinute
            )
            // 不额外指定 flexTimeInterval，避免部分 WorkManager 版本将首轮执行延后到
            // initialDelay + (repeatInterval - flexInterval)，确保首轮尽量贴合用户设定的时刻触发。
            val request = PeriodicWorkRequestBuilder<ScheduledBackupWorker>(
                repeatInterval = DEFAULT_REPEAT_INTERVAL_HOURS,
                repeatIntervalTimeUnit = TimeUnit.HOURS
            )
                .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .addTag(WORK_TAG)
                .build()

            workManager.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE,
                request
            )
            Log.i(
                TAG,
                "已调度定时自动备份：目标时间=${config.formattedTime()}，首次延迟=${initialDelayMs / 60_000L}分钟"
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

        /**
         * 周期性自动增量备份的全局唯一 WorkManager 任务名称。
         */
        const val UNIQUE_WORK_NAME = "cratebackup_auto_incremental"

        /**
         * 桌面小组件一键即时增量备份的唯一一次性任务名称。
         */
        const val UNIQUE_ONE_TIME_WORK_NAME = "cratebackup_quick_incremental_now"

        /**
         * Worker 输入参数键名：为 `true` 时跳过开关与夜间时段（`00:00..05:59`）限制立即执行。
         */
        const val INPUT_FORCE_RUN = "input_force_run"

        /**
         * 计算距离下一次定时备份目标时刻的初始延迟毫秒数。
         *
         * 计算规则：
         * - 将 [targetHour] 钳制到 `0..23`、[targetMinute] 钳制到 `0..59`；
         * - 以 [nowMillis] 在 [zoneId] 时区对应的当天日期构造目标时刻（秒与纳秒归零）；
         * - 若今日目标时刻晚于当前时间，则返回今日剩余延迟；
         * - 若今日目标时刻等于或早于当前时间，则顺延至次日同一时刻，避免立即触发或产生非正延迟。
         *
         * @param targetHour 目标执行小时（24 小时制 `0..23`）。
         * @param targetMinute 目标执行分钟（`0..59`）。
         * @param nowMillis 当前 epoch 毫秒时间戳，默认取系统时间。
         * @param zoneId 用于本地日期与跨天（含夏令时）计算的时区，默认取系统默认时区。
         * @return 严格大于 `0` 的初始延迟毫秒数。
         */
        fun calculateInitialDelayMillis(
            targetHour: Int,
            targetMinute: Int,
            nowMillis: Long = System.currentTimeMillis(),
            zoneId: ZoneId = ZoneId.systemDefault()
        ): Long {
            val safeHour = targetHour.coerceIn(0, 23)
            val safeMinute = targetMinute.coerceIn(0, 59)
            val now = Instant.ofEpochMilli(nowMillis).atZone(zoneId)
            var nextRun = now
                .withHour(safeHour)
                .withMinute(safeMinute)
                .withSecond(0)
                .withNano(0)
            // 使用 ZonedDateTime.plusDays(1) 在夏令时切换日也能保持用户设定的本地墙钟时刻不变。
            if (!nextRun.isAfter(now)) {
                nextRun = nextRun.plusDays(1)
            }
            return Duration.between(now, nextRun).toMillis().coerceAtLeast(1L)
        }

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
