package io.cratebackup.app.data

/**
 * 传输速率展示平滑与节流器。
 *
 * 底层 Rust 原生引擎每 50ms 回调一次实时速率，若直接渲染会导致界面数字高速闪烁难以辨认。
 * 本类采用 EMA 低通滤波 + 固定时间窗口（默认 `650ms`）节流策略：
 * - 首次收到正速率时立即展示，避免启动阶段长期停留在 `0`；
 * - 连续传输时仅每隔 `updateIntervalMs` 刷新一次展示值，并平滑吸收 Wi-Fi 突发波动；
 * - 调用 [reset] 时立即归零，用于任务结束、取消或进入重连态。
 *
 * 非线程安全，请在单一状态更新路径或加锁后使用。
 *
 * @property updateIntervalMs 两次展示值刷新之间的最小间隔（毫秒）。
 * @property emaAlpha 新样本权重（`0.0..1.0`，越小越稳）。
 */
class TransferSpeedSmoother(
    private val updateIntervalMs: Long = DEFAULT_UPDATE_INTERVAL_MS,
    private val emaAlpha: Double = DEFAULT_EMA_ALPHA
) {

    private var smoothedSpeed: Double = 0.0
    private var displayedSpeed: Long = 0L
    private var lastPublishAtMs: Long = 0L

    /**
     * 录入一次底层采样速率并返回当前应该展示给用户的稳定速率（字节/秒）。
     *
     * @param rawSpeedBytesPerSec 底层上报的原始速率（字节/秒）。
     * @param nowMs 单调时间戳（毫秒）。
     * @return 平滑节流后的展示速率（字节/秒）。
     */
    fun sample(rawSpeedBytesPerSec: Long, nowMs: Long): Long {
        if (rawSpeedBytesPerSec <= 0L) {
            return displayedSpeed
        }
        smoothedSpeed = if (smoothedSpeed <= 0.0) {
            rawSpeedBytesPerSec.toDouble()
        } else {
            smoothedSpeed * (1.0 - emaAlpha) + rawSpeedBytesPerSec.toDouble() * emaAlpha
        }
        if (displayedSpeed == 0L || nowMs - lastPublishAtMs >= updateIntervalMs) {
            displayedSpeed = smoothedSpeed.toLong().coerceAtLeast(0L)
            lastPublishAtMs = nowMs
        }
        return displayedSpeed
    }

    /**
     * 重置平滑器状态，下次正速率采样将立即重新显示。
     */
    fun reset() {
        smoothedSpeed = 0.0
        displayedSpeed = 0L
        lastPublishAtMs = 0L
    }

    companion object {
        /** 默认速率展示刷新间隔（650ms，兼顾可读性与实时感）。 */
        const val DEFAULT_UPDATE_INTERVAL_MS: Long = 650L

        /** 默认 EMA 平滑系数。 */
        const val DEFAULT_EMA_ALPHA: Double = 0.25
    }
}
