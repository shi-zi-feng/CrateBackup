package io.cratebackup.app.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.cratebackup.app.nativebridge.BackupProgressCallback
import io.cratebackup.app.nativebridge.DefaultRustNativeEngine
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 预埋 `adb` 自动化性能压测广播接收器（Debug 与 Release 构建均保留）。
 *
 * 触发命令示例：
 * `adb shell am broadcast -n io.cratebackup.app/.debug.BenchmarkTriggerReceiver -a io.cratebackup.app.DEBUG_BENCHMARK --es suite all --es workload all --es scale quick`
 *
 * 收到广播后通过 `goAsync()` 切换至 `Dispatchers.IO` 调用 Rust 原生引擎执行 4 套件合成数据集压测，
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
        if (intent.action != ACTION_DEBUG_BENCHMARK) return

        val suite = intent.getStringExtra(EXTRA_SUITE)?.takeIf { it.isNotBlank() } ?: "all"
        val workload = intent.getStringExtra(EXTRA_WORKLOAD)?.takeIf { it.isNotBlank() } ?: "all"
        val scale = intent.getStringExtra(EXTRA_SCALE)?.takeIf { it.isNotBlank() } ?: "quick"

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        scope.launch {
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

                val outputJson = report.rawJson.ifBlank {
                    """{"ok":${report.ok},"error":"${report.error ?: "empty"}"}"""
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
                pendingResult.finish()
            }
        }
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
         * 落盘到 `cacheDir` 的 UTF-8 JSON 报告文件名。
         */
        const val REPORT_FILE_NAME = "cratebackup_bench_report.json"

        private const val TAG = "CrateBackup.Bench"
    }
}
