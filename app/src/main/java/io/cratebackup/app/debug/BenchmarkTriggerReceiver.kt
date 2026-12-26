package io.cratebackup.app.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import io.cratebackup.app.BuildConfig
import io.cratebackup.app.data.InstalledAppScanner
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.data.SystemAppStatsProvider
import io.cratebackup.app.nativebridge.BackupProgressCallback
import io.cratebackup.app.nativebridge.DefaultRustNativeEngine
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * 预埋 `adb` 自动化性能压测广播接收器（仅 Debug 构建注册，Release 由 `app/src/release/AndroidManifest.xml` 移除）。
 *
 * 触发命令示例：
 * `adb shell am broadcast -n io.cratebackup.app/.debug.BenchmarkTriggerReceiver -a io.cratebackup.app.DEBUG_BENCHMARK --es suite all --es workload all --es scale quick`
 *
 * 收到广播后通过 `goAsync()` 切换至 `Dispatchers.IO` 调用 Rust 原生引擎执行 4 套件合成数据集压测
 * （`quick` 规模适用于 `goAsync()` 时间窗；`standard` 全量套件耗时较长，建议后续改为前台服务/WorkManager 触发），
 * 将显式 UTF-8 编码的 JSON 报告落盘至 `cacheDir/cratebackup_bench_report.json`，
 * 并在 Logcat `CrateBackup.Bench` 标签下输出 `[BENCH_RESULT]` 与 `[BENCH_DONE]` 结构化日志。
 */
class BenchmarkTriggerReceiver : BroadcastReceiver() {

    /**
     * 响应 `io.cratebackup.app.DEBUG_BENCHMARK` 广播并在后台协程异步执行 Rust 性能压测。
     *
     * @param context 广播上下文。
     * @param intent 携带 `suite`、`workload`、`scale` 可选参数的意图对象。
     */
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        if (intent.action != ACTION_DEBUG_BENCHMARK) return

        val suite = intent.getStringExtra(EXTRA_SUITE)?.takeIf { it.isNotBlank() } ?: "all"
        val workload = intent.getStringExtra(EXTRA_WORKLOAD)?.takeIf { it.isNotBlank() } ?: "all"
        val scale = intent.getStringExtra(EXTRA_SCALE)?.takeIf { it.isNotBlank() } ?: "quick"
        val targetPkg = intent.getStringExtra(EXTRA_TARGET_PKG)?.takeIf { it.isNotBlank() }
            ?: "com.tencent.mm"

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val broadcastJob = SupervisorJob()
        val scope = CoroutineScope(broadcastJob + Dispatchers.IO)

        scope.launch {
            try {
                if (suite == "app_stats") {
                    try {
                        runAppStatsBenchmark(appContext, targetPkg)
                    } catch (t: Throwable) {
                        Log.e(
                            TAG,
                            "[APP_STATS_BENCH_DONE] ok=false error=${t.message ?: t.javaClass.simpleName}",
                            t
                        )
                    }
                    return@launch
                }
                val workDir = File(appContext.cacheDir, "cratebackup_bench_work").apply { mkdirs() }
                val cancelFlag = File(workDir, "bench_cancel_${System.currentTimeMillis()}.flag")
                val reportFile = File(appContext.cacheDir, REPORT_FILE_NAME)

                try {
                    Log.i(
                        TAG,
                        "[BENCH_START] suite=$suite workload=$workload scale=$scale"
                    )
                    val engine = DefaultRustNativeEngine()
                    val report = engine.runBenchmarkSuite(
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
                            ) = Unit
                        }
                    )

                    // 使用 JSONObject 构建兜底错误载荷，确保特殊字符被正确转义。
                    val outputJson = report.rawJson.ifBlank {
                        JSONObject()
                            .put("ok", report.ok)
                            .put("error", report.error ?: "empty")
                            .toString()
                    }
                    reportFile.writeText(outputJson, Charsets.UTF_8)

                    for (entry in report.results) {
                        Log.i(
                            TAG,
                            "[BENCH_RESULT] suite=${entry.suite} workload=${entry.workload} " +
                                "files=${entry.filesCount} totalBytes=${entry.totalBytes} " +
                                "outputBytes=${entry.outputBytes} elapsedMs=${entry.elapsedMs} " +
                                "throughputMBps=${"%.2f".format(entry.throughputMBps)} " +
                                "ratio=${"%.3f".format(entry.compressionRatio)} " +
                                "skipped=${entry.skippedFiles} blake3=${entry.blake3Verified}"
                        )
                    }

                    Log.i(
                        TAG,
                        "[BENCH_DONE] ok=${report.ok} scale=${report.scale} " +
                            "entries=${report.results.size} totalElapsedMs=${report.totalElapsedMs} " +
                            "report=${reportFile.absolutePath} error=${report.error ?: "none"}"
                    )
                } catch (t: Throwable) {
                    Log.e(TAG, "[BENCH_DONE] ok=false error=${t.message ?: t.javaClass.simpleName}", t)
                } finally {
                    cancelFlag.delete()
                }
            } finally {
                // 收尾释放广播句柄并取消本次临时协程作用域，避免残留子任务。
                pendingResult.finish()
                broadcastJob.cancel()
            }
        }
    }

    /**
     * 在实机上对比原版 JVM/Shell 统计与新版 Rust + 系统设置数据复用统计的耗时与体积结果（覆盖有 Root 与无 Root）。
     *
     * @param appContext 应用上下文。
     * @param targetPkg 重点验证的目标包名（默认为微信 `com.tencent.mm`）。
     */
    private suspend fun runAppStatsBenchmark(appContext: Context, targetPkg: String) {
        val rootHelper = RootShellHelper()
        val scanner = InstalledAppScanner(appContext, rootHelper)
        val engine = DefaultRustNativeEngine()
        val statsProvider = SystemAppStatsProvider(appContext, rootHelper, engine)

        val rootAvailable = rootHelper.isRootAvailable()
        val scanResult = scanner.scanInstalledApps(includeSystemApps = false, rootAvailable = rootAvailable)
        val allUserApps = scanResult.apps
        val targetApps = allUserApps.filter { it.packageName == targetPkg }
        val targetMainApp = targetApps.filter { it.userId == 0 }
        val userIds = scanResult.availableUsers.map { it.first }
        val primaryKey = "0:$targetPkg"

        Log.i(
            TAG,
            "[APP_STATS_BENCH_START] targetPkg=$targetPkg root=$rootAvailable " +
                "scannedUserApps=${allUserApps.size} targetEntries=${targetApps.size} users=$userIds"
        )

        val cases = JSONArray()

        fun recordCase(name: String, mode: String, scope: String, elapsedMs: Long, targetBytes: Long, count: Int, note: String) {
            cases.put(
                JSONObject()
                    .put("name", name)
                    .put("mode", mode)
                    .put("scope", scope)
                    .put("elapsed_ms", elapsedMs)
                    .put("target_bytes", targetBytes)
                    .put("measured_count", count)
                    .put("note", note)
            )
            Log.i(
                TAG,
                "[APP_STATS_BENCH] case=$name mode=$mode scope=$scope " +
                    "elapsedMs=$elapsedMs targetBytes=$targetBytes count=$count note=$note"
            )
        }

        // 1. 有 Root：新版 Rust + 系统设置数据复用（目标应用 + 全量用户应用）
        if (rootAvailable) {
            val tNewTarget = SystemClock.elapsedRealtime()
            val newTargetMap = statsProvider.measureAppDataSizes(targetApps, rootAvailable = true)
            val newTargetMs = SystemClock.elapsedRealtime() - tNewTarget
            recordCase(
                name = "rust_system_stats_root_target",
                mode = "root",
                scope = "target_only",
                elapsedMs = newTargetMs,
                targetBytes = newTargetMap[primaryKey] ?: -1L,
                count = newTargetMap.size,
                note = "StorageStatsManager+diskstats_cache+Rust (clone=${newTargetMap["999:$targetPkg"] ?: -1L})"
            )

            val tNewAll = SystemClock.elapsedRealtime()
            val newAllMap = statsProvider.measureAppDataSizes(allUserApps, rootAvailable = true)
            val newAllMs = SystemClock.elapsedRealtime() - tNewAll
            recordCase(
                name = "rust_system_stats_root_all",
                mode = "root",
                scope = "all_user_apps",
                elapsedMs = newAllMs,
                targetBytes = newAllMap[primaryKey] ?: -1L,
                count = newAllMap.size,
                note = "StorageStatsManager+diskstats_cache+Rust"
            )

            // 2. 有 Root：原版 JVM + du -sk（仅目标包 vs 原版全盘 du -sk）
            val tOldTarget = SystemClock.elapsedRealtime()
            val oldTargetDu = rootHelper.measureScopedPackagesDuStdout(mapOf(0 to listOf(targetPkg)))
            val oldTargetMap = RootShellHelper.parseBatchedDuOutput(oldTargetDu)
            val oldTargetMs = SystemClock.elapsedRealtime() - tOldTarget
            recordCase(
                name = "legacy_jvm_du_root_target",
                mode = "root",
                scope = "target_only",
                elapsedMs = oldTargetMs,
                targetBytes = oldTargetMap[primaryKey] ?: -1L,
                count = oldTargetMap.size,
                note = "su du -sk 仅目标包 + Kotlin 解析"
            )

            val tOldAll = SystemClock.elapsedRealtime()
            val oldAllMap = rootHelper.measureAllAppsDataSizesBatched(userIds)
            val oldAllMs = SystemClock.elapsedRealtime() - tOldAll
            recordCase(
                name = "legacy_jvm_du_root_all",
                mode = "root",
                scope = "all_user_apps",
                elapsedMs = oldAllMs,
                targetBytes = oldAllMap[primaryKey] ?: -1L,
                count = oldAllMap.size,
                note = "原版 su du -sk /* 全量扫描 + Kotlin 解析"
            )
        }

        // 3. 无 Root（带系统使用情况访问权限）：新版 Rust + StorageStatsManager
        val usageGrantedNow = statsProvider.hasUsageStatsAccess()
        if (usageGrantedNow) {
            val tNoRootSysTarget = SystemClock.elapsedRealtime()
            val noRootSysTargetMap = statsProvider.measureAppDataSizes(targetMainApp, rootAvailable = false)
            val noRootSysTargetMs = SystemClock.elapsedRealtime() - tNoRootSysTarget
            recordCase(
                name = "rust_system_stats_nonroot_usage_target",
                mode = "non_root_with_usage_stats",
                scope = "target_only",
                elapsedMs = noRootSysTargetMs,
                targetBytes = noRootSysTargetMap[primaryKey] ?: -1L,
                count = noRootSysTargetMap.size,
                note = "无Root复用系统 StorageStatsManager + Rust"
            )

            val tNoRootSysAll = SystemClock.elapsedRealtime()
            val noRootSysAllMap = statsProvider.measureAppDataSizes(
                allUserApps.filter { it.userId == 0 },
                rootAvailable = false
            )
            val noRootSysAllMs = SystemClock.elapsedRealtime() - tNoRootSysAll
            recordCase(
                name = "rust_system_stats_nonroot_usage_all",
                mode = "non_root_with_usage_stats",
                scope = "all_user_apps",
                elapsedMs = noRootSysAllMs,
                targetBytes = noRootSysAllMap[primaryKey] ?: -1L,
                count = noRootSysAllMap.size,
                note = "无Root复用系统 StorageStatsManager + Rust"
            )
        }

        // 4. 无 Root（无系统使用情况访问权限兜底）：对比原版 JVM File.listFiles vs 新版 Rust 多线程目录遍历
        val mainOnlyApps = allUserApps.filter { it.userId == 0 }
        val tLegacyNoRootTarget = SystemClock.elapsedRealtime()
        val legacyNoRootTargetMap = scanner.measureNonRootExternalDataSizes(targetMainApp)
        val legacyNoRootTargetMs = SystemClock.elapsedRealtime() - tLegacyNoRootTarget
        recordCase(
            name = "legacy_jvm_walk_nonroot_target",
            mode = "non_root_no_usage_stats",
            scope = "target_only",
            elapsedMs = legacyNoRootTargetMs,
            targetBytes = legacyNoRootTargetMap[primaryKey] ?: 0L,
            count = legacyNoRootTargetMap.size,
            note = "原版 Kotlin File.listFiles 递归遍历"
        )

        val tLegacyNoRootAll = SystemClock.elapsedRealtime()
        val legacyNoRootAllMap = scanner.measureNonRootExternalDataSizes(mainOnlyApps)
        val legacyNoRootAllMs = SystemClock.elapsedRealtime() - tLegacyNoRootAll
        recordCase(
            name = "legacy_jvm_walk_nonroot_all",
            mode = "non_root_no_usage_stats",
            scope = "all_user_apps",
            elapsedMs = legacyNoRootAllMs,
            targetBytes = legacyNoRootAllMap[primaryKey] ?: 0L,
            count = legacyNoRootAllMap.size,
            note = "原版 Kotlin File.listFiles 全量遍历"
        )

        val fallbackTargetReq = SystemAppStatsProvider.buildRustAggregateRequestJson(
            storageStats = emptyList(),
            diskStatsCacheJson = null,
            duFallbackStdout = null,
            fallbackDirs = targetMainApp.map { it.appKey to listOf("/sdcard/Android/data/${it.packageName}/files") }
        )
        val tRustWalkTarget = SystemClock.elapsedRealtime()
        val rustWalkTargetRes = engine.aggregateAppDataStats(fallbackTargetReq)
        val rustWalkTargetMs = SystemClock.elapsedRealtime() - tRustWalkTarget
        recordCase(
            name = "rust_walk_nonroot_target",
            mode = "non_root_no_usage_stats",
            scope = "target_only",
            elapsedMs = rustWalkTargetMs,
            targetBytes = rustWalkTargetRes.items[primaryKey]?.dataBytes ?: 0L,
            count = rustWalkTargetRes.totalApps,
            note = "Rust 原生目录遍历兜底"
        )

        val fallbackAllReq = SystemAppStatsProvider.buildRustAggregateRequestJson(
            storageStats = emptyList(),
            diskStatsCacheJson = null,
            duFallbackStdout = null,
            fallbackDirs = mainOnlyApps.map { it.appKey to listOf("/sdcard/Android/data/${it.packageName}/files") }
        )
        val tRustWalkAll = SystemClock.elapsedRealtime()
        val rustWalkAllRes = engine.aggregateAppDataStats(fallbackAllReq)
        val rustWalkAllMs = SystemClock.elapsedRealtime() - tRustWalkAll
        recordCase(
            name = "rust_walk_nonroot_all",
            mode = "non_root_no_usage_stats",
            scope = "all_user_apps",
            elapsedMs = rustWalkAllMs,
            targetBytes = rustWalkAllRes.items[primaryKey]?.dataBytes ?: 0L,
            count = rustWalkAllRes.totalApps,
            note = "Rust 多线程目录遍历兜底"
        )

        val reportFile = File(appContext.cacheDir, APP_STATS_REPORT_FILE_NAME)
        val reportJson = JSONObject()
            .put("ok", true)
            .put("target_pkg", targetPkg)
            .put("root_available", rootAvailable)
            .put("usage_stats_granted", usageGrantedNow)
            .put("scanned_user_apps", allUserApps.size)
            .put("cases", cases)
            .toString(2)
        reportFile.writeText(reportJson, Charsets.UTF_8)
        Log.i(
            TAG,
            "[APP_STATS_BENCH_DONE] ok=true cases=${cases.length()} report=${reportFile.absolutePath}"
        )
    }

    companion object {
        /**
         * 触发性能压测的广播 Action 常量。
         */
        const val ACTION_DEBUG_BENCHMARK = "io.cratebackup.app.DEBUG_BENCHMARK"

        /**
         * 压测套件 Extra 键名（`local_full` | `incremental` | `ftp` | `lan` | `all`）。
         */
        const val EXTRA_SUITE = "suite"

        /**
         * 负载模型 Extra 键名（`small_files` | `large_files` | `mixed` | `all`）。
         */
        const val EXTRA_WORKLOAD = "workload"

        /**
         * 数据规模 Extra 键名（`quick` | `standard`）。
         */
        const val EXTRA_SCALE = "scale"

        /**
         * 目标压测包名 Extra 键名（仅 `suite=app_stats` 生效，默认 `com.tencent.mm`）。
         */
        const val EXTRA_TARGET_PKG = "target_pkg"

        /**
         * 落盘到 `cacheDir` 的 UTF-8 JSON 报告文件名。
         */
        const val REPORT_FILE_NAME = "cratebackup_bench_report.json"

        /**
         * 应用数据体积统计专项基准报告文件名。
         */
        const val APP_STATS_REPORT_FILE_NAME = "cratebackup_app_stats_bench.json"

        private const val TAG = "CrateBackup.Bench"
    }
}
