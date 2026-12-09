package io.cratebackup.app.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/**
 * 电池优化白名单检测与跳转助手。
 *
 * 用于引导用户将 CrateBackup 加入系统“忽略电池优化”白名单，降低大体积应用备份、
 * 局域网传输及夜间定时增量备份在后台被系统 Doze/省电策略强杀的概率。
 */
object BatteryOptimizationHelper {

    /**
     * 检测当前应用是否已处于系统“忽略电池优化”白名单中。
     *
     * 在受限 ROM 或系统服务不可用时安全降级返回 `false`，绝不向调用方抛出异常。
     *
     * @param context 应用或界面上下文。
     * @return 若已被忽略电池优化返回 `true`，否则返回 `false`。
     */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return runCatching {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        }.getOrDefault(false)
    }

    /**
     * 构造请求忽略电池优化的系统设置 [Intent]。
     *
     * 优先构造针对当前包名的直达弹窗 [Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS]；
     * 若目标设备 ROM 裁剪了该隐式页面，则依次降级为电池优化总表页面与应用详情页面，确保调用方拉起时不崩溃。
     *
     * @param context 应用或界面上下文。
     * @return 可直接传入 `startActivity` 的安全 [Intent]。
     */
    @SuppressLint("BatteryLife")
    fun buildIgnoreBatteryOptimizationIntent(context: Context): Intent {
        val packageUri = Uri.parse("package:${context.packageName}")
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = packageUri
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pm = context.packageManager
        if (runCatching { directIntent.resolveActivity(pm) != null }.getOrDefault(false)) {
            return directIntent
        }

        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { listIntent.resolveActivity(pm) != null }.getOrDefault(false)) {
            return listIntent
        }

        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = packageUri
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
