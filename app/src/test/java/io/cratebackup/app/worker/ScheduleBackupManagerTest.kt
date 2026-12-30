package io.cratebackup.app.worker

import io.cratebackup.app.domain.ScheduleBackupConfig
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ScheduleBackupConfig] 默认兼容策略与 [ScheduleBackupManager.calculateInitialDelayMillis]
 * 定时执行延迟计算逻辑的单元测试。
 */
class ScheduleBackupManagerTest {

    private val utcZone: ZoneId = ZoneId.of("UTC")

    /**
     * 构造指定 UTC 本地日期时间的 epoch 毫秒时间戳，消除测试机本地时区与夏令时差异。
     *
     * @param year 年份。
     * @param month 月份（`1..12`）。
     * @param day 日期（`1..31`）。
     * @param hour 小时（`0..23`）。
     * @param minute 分钟（`0..59`）。
     * @param second 秒（`0..59`）。
     * @param nano 纳秒（`0..999_999_999`）。
     * @return 对应的 epoch 毫秒值。
     */
    private fun utcMillis(
        year: Int = 2026,
        month: Int = 6,
        day: Int = 15,
        hour: Int,
        minute: Int,
        second: Int = 0,
        nano: Int = 0
    ): Long {
        return ZonedDateTime.of(year, month, day, hour, minute, second, nano, utcZone)
            .toInstant()
            .toEpochMilli()
    }

    /**
     * 验证 [ScheduleBackupConfig] 的默认值为凌晨 `02:00` 且保持原有 `nightOnly = true` 行为兼容，
     * 防止历史用户升级后定时策略行为突变。
     */
    @Test
    fun defaultConfig_usesTwoAmAndKeepsLegacyCompatibility() {
        val config = ScheduleBackupConfig()

        assertFalse(config.enabled)
        assertTrue(config.requireCharging)
        assertTrue(config.requireWifi)
        assertTrue(config.nightOnly)
        assertEquals(5, config.maxRetainedSnapshots)
        assertEquals(2, config.scheduledHour)
        assertEquals(0, config.scheduledMinute)
        assertEquals("02:00", config.formattedTime())
    }

    /**
     * 验证 [ScheduleBackupConfig.formattedTime] 对补零与越界数值的钳制行为，
     * 防止异常持久化值导致界面显示非法时间（如 `25:-3`）。
     */
    @Test
    fun formattedTime_padsZeroAndClampsOutOfRangeValues() {
        assertEquals("00:05", ScheduleBackupConfig(scheduledHour = 0, scheduledMinute = 5).formattedTime())
        assertEquals("23:59", ScheduleBackupConfig(scheduledHour = 23, scheduledMinute = 59).formattedTime())
        assertEquals("00:00", ScheduleBackupConfig(scheduledHour = -3, scheduledMinute = -10).formattedTime())
        assertEquals("23:59", ScheduleBackupConfig(scheduledHour = 99, scheduledMinute = 99).formattedTime())
    }

    /**
     * 验证当前时间**早于**目标时间时，返回当日剩余毫秒差而不误顺延至次日。
     */
    @Test
    fun calculateInitialDelay_beforeTargetTime_schedulesSameDay() {
        val now = utcMillis(hour = 1, minute = 0)
        val delay = ScheduleBackupManager.calculateInitialDelayMillis(
            targetHour = 2,
            targetMinute = 30,
            nowMillis = now,
            zoneId = utcZone
        )

        assertEquals(90L * 60_000L, delay)
    }

    /**
     * 验证当前时间**恰好等于**目标时间时，顺延 24 小时至次日同一时刻，
     * 防止用户在当前时刻点保存配置后立即重复触发。
     */
    @Test
    fun calculateInitialDelay_equalToTargetTime_schedulesNextDay() {
        val now = utcMillis(hour = 2, minute = 0)
        val delay = ScheduleBackupManager.calculateInitialDelayMillis(
            targetHour = 2,
            targetMinute = 0,
            nowMillis = now,
            zoneId = utcZone
        )

        assertEquals(24L * 60L * 60_000L, delay)
    }

    /**
     * 验证当前时间**晚于**目标时间（包含仅超出 1 毫秒的场景）时，顺延至次日目标时刻，
     * 防止出现 0 或负数延迟。
     */
    @Test
    fun calculateInitialDelay_afterTargetTime_schedulesNextDay() {
        val afternoon = utcMillis(hour = 14, minute = 30)
        val afternoonDelay = ScheduleBackupManager.calculateInitialDelayMillis(
            targetHour = 2,
            targetMinute = 0,
            nowMillis = afternoon,
            zoneId = utcZone
        )
        assertEquals((11L * 60L + 30L) * 60_000L, afternoonDelay)

        val oneMsPast = utcMillis(hour = 2, minute = 0, second = 0, nano = 1_000_000)
        val oneMsPastDelay = ScheduleBackupManager.calculateInitialDelayMillis(
            targetHour = 2,
            targetMinute = 0,
            nowMillis = oneMsPast,
            zoneId = utcZone
        )
        assertEquals(24L * 60L * 60_000L - 1L, oneMsPastDelay)
    }

    /**
     * 验证边界时刻 `00:00` 与 `23:59` 的跨天延迟计算准确性，避免午夜边界差 1 分钟或 1 天。
     */
    @Test
    fun calculateInitialDelay_handlesMidnightAndEndOfDayBoundaries() {
        // 23:59:30 -> 次日 00:00:00，应为 30 秒
        val beforeMidnight = utcMillis(hour = 23, minute = 59, second = 30)
        assertEquals(
            30_000L,
            ScheduleBackupManager.calculateInitialDelayMillis(
                targetHour = 0,
                targetMinute = 0,
                nowMillis = beforeMidnight,
                zoneId = utcZone
            )
        )

        // 00:00:00 -> 当日 23:59:00，应为 23 小时 59 分钟
        val atMidnight = utcMillis(hour = 0, minute = 0)
        assertEquals(
            (23L * 60L + 59L) * 60_000L,
            ScheduleBackupManager.calculateInitialDelayMillis(
                targetHour = 23,
                targetMinute = 59,
                nowMillis = atMidnight,
                zoneId = utcZone
            )
        )

        // 23:59:00 -> 次日 23:59:00，应为整 24 小时
        val atEndOfDay = utcMillis(hour = 23, minute = 59)
        assertEquals(
            24L * 60L * 60_000L,
            ScheduleBackupManager.calculateInitialDelayMillis(
                targetHour = 23,
                targetMinute = 59,
                nowMillis = atEndOfDay,
                zoneId = utcZone
            )
        )
    }

    /**
     * 验证跨月/跨年日期（`2026-12-31 23:30` -> `2027-01-01 00:15`）延迟计算无溢出或日期错乱。
     */
    @Test
    fun calculateInitialDelay_handlesYearRollover() {
        val newYearsEve = utcMillis(year = 2026, month = 12, day = 31, hour = 23, minute = 30)
        val delay = ScheduleBackupManager.calculateInitialDelayMillis(
            targetHour = 0,
            targetMinute = 15,
            nowMillis = newYearsEve,
            zoneId = utcZone
        )

        assertEquals(45L * 60_000L, delay)
    }

    /**
     * 验证传入越界小时/分钟时自动钳制为有效范围（`25:-5` -> `23:00`），避免抛出 `DateTimeException`。
     */
    @Test
    fun calculateInitialDelay_clampsOutOfRangeHourAndMinute() {
        val now = utcMillis(hour = 22, minute = 0)
        val delay = ScheduleBackupManager.calculateInitialDelayMillis(
            targetHour = 25,
            targetMinute = -5,
            nowMillis = now,
            zoneId = utcZone
        )

        assertEquals(60L * 60_000L, delay)
    }

    /**
     * 验证 [ScheduledBackupWorker.isNightHour] 保持既有 `00:00..05:59` 夜间判定窗口不变，
     * 确保默认 `02:00` 位于夜间窗口内。
     */
    @Test
    fun isNightHour_matchesLegacyWindowAndDefaultHour() {
        assertTrue(ScheduledBackupWorker.isNightHour(ScheduleBackupConfig.DEFAULT_SCHEDULED_HOUR))
        assertTrue(ScheduledBackupWorker.isNightHour(0))
        assertTrue(ScheduledBackupWorker.isNightHour(5))
        assertFalse(ScheduledBackupWorker.isNightHour(6))
        assertFalse(ScheduledBackupWorker.isNightHour(12))
        assertFalse(ScheduledBackupWorker.isNightHour(23))
    }

    /**
     * 验证定时备份保留原有自动留存行为，而小组件一键备份不会删除来源不明的旧手动归档。
     */
    @Test
    fun shouldRunAutomaticRetention_skipsOneTimeManualBackup() {
        assertTrue(ScheduledBackupWorker.shouldRunAutomaticRetention(forceRun = false))
        assertFalse(ScheduledBackupWorker.shouldRunAutomaticRetention(forceRun = true))
    }
}
