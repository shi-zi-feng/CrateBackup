package io.cratebackup.app.extended

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.os.Process
import android.os.SystemClock
import android.util.Log
import io.cratebackup.app.data.BackupPipelineRepository
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.domain.MediaKind
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 将所选相册文件交给 Rust 特权进程落盘，重叠执行媒体扫描，并在返回前等待系统索引回调。
 */
internal object RootMediaRestore {
    /** 单次提交给媒体扫描器的最大路径数，避免一次排入过多扫描任务。 */
    private const val SCAN_BATCH_SIZE = 128

    /** 等待已发布媒体完成系统索引的总时限，避免系统扫描服务异常时恢复任务无限挂起。 */
    private const val SCAN_WAIT_TIMEOUT_MS = 120_000L

    /** 仅输出不含媒体路径的扫描诊断信息。 */
    private const val TAG = "RootMediaRestore"

    /** 特权进程逐个输出已完成文件的 JSON 字符串所用的前缀。 */
    private const val MEDIA_PREFIX = "@@MEDIA:"

    /** 写入取消标志后等待 Rust 协作退出的最长宽限时间（毫秒），超时后强制终止子进程避免永久挂起。 */
    private const val CANCEL_GRACE_MS = 5_000L

    /** 特权进程最终状态 JSON 所用的前缀。 */
    private const val RESULT_PREFIX = "@@RESULT:"

    /**
     * 在调用方的 IO 协程准备应用私有的 UTF-8 任务文件，并等待 Rust 执行恢复。
     *
     * @param context 应用上下文，用于定位私有缓存、CLI 和当前用户可见的共享存储。
     * @param rootShellHelper 启动并读取特权进程输出的执行器。
     * @param source 归档内已解包的照片或视频目录。
     * @param kind 待恢复的媒体分类。
     * @param files 应用根据文件夹选项筛选出的源文件。
     * @param shouldCancel 取消状态回调，可由进程轮询线程调用。
     * @param elapsedRealtimeMs 单调时钟函数（毫秒），默认使用 [SystemClock.elapsedRealtime]；供测试注入替身。
     * @return Rust 已发布与内容重复跳过的数量；返回前等待新文件完成媒体库扫描。
     *         扫描超时时仍保留已恢复文件并记录诊断。
     * @throws IOException 当无法启动 CLI、恢复失败或结果不完整时抛出，不重试已发布文件。
     * @throws CancellationException 当任务取消时抛出，已发布文件仍会提交扫描。
     */
    @Suppress("DEPRECATION")
    suspend fun restore(
        context: Context,
        rootShellHelper: RootShellHelper,
        source: File,
        kind: MediaKind,
        files: List<File>,
        shouldCancel: () -> Boolean,
        elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() }
    ): MediaRestoreReport {
        val cli = File(context.applicationInfo.nativeLibraryDir, BackupPipelineRepository.ROOT_CLI_BIN_NAME)
        if (!cli.isFile || !cli.canExecute()) throw IOException("Rust 相册恢复组件不可用")
        val storageRoot = Environment.getExternalStorageDirectory()
        val taskDir = Files.createTempDirectory(context.cacheDir.toPath(), "media-restore-").toFile()
        val cancelFlag = File(taskDir, "cancel")
        val pendingScan = ArrayList<String>(SCAN_BATCH_SIZE)
        val scanCompletions = ArrayList<Deferred<Boolean>>()
        val published = AtomicInteger(0)
        val status = AtomicReference<JSONObject?>(null)
        // 使用 -1L 作为尚未写入取消标志的哨兵，避免单调时钟为 0ms 时重复重置宽限起点。
        val cancelFlagCreatedAtMs = AtomicLong(-1L)
        try {
            // 优先直接解析源目录并核验标准后缀，避免写死父级层数导致布局变化时错位。
            val sourcePath = source.canonicalFile
            val expectedSuffix = "extended/gallery/${kind.archiveSubDir}"
            if (!sourcePath.invariantSeparatorsPath.endsWith(expectedSuffix)) {
                throw IOException("相册载荷目录无效")
            }
            val request = JSONObject()
                .put("sourceDir", sourcePath.absolutePath)
                .put("kind", kind.archiveSubDir)
                .put("userId", Process.myUid() / 100_000)
                .put("relativePaths", JSONArray(files.map { it.relativeTo(source).invariantSeparatorsPath }))
                .put("cancelFlagPath", cancelFlag.absolutePath)
            val requestFile = File(taskDir, "request.json")
            requestFile.writeText(request.toString(), Charsets.UTF_8)

            val command = "exec " + RootShellHelper.quoteShellArg(cli.absolutePath) +
                " --restore-media --request " + RootShellHelper.quoteShellArg(requestFile.absolutePath)
            // 即使父协程被取消，也等待 Rust 处理标志并清理未完成文件；超过宽限时间则允许强杀防止卡死。
            val result = withContext(NonCancellable) {
                rootShellHelper.execSu(
                    command = command,
                    timeoutMs = 1_800_000L,
                    cancelCheck = {
                        if (!shouldCancel()) {
                            false
                        } else {
                            val created = runCatching { cancelFlag.exists() || cancelFlag.createNewFile() }
                                .getOrDefault(false)
                            if (!created) {
                                true
                            } else {
                                val now = elapsedRealtimeMs()
                                val first = cancelFlagCreatedAtMs.compareAndSet(-1L, now)
                                !first && (now - cancelFlagCreatedAtMs.get() >= CANCEL_GRACE_MS)
                            }
                        }
                    },
                    onStdoutLine = { line ->
                        when {
                            line.startsWith(MEDIA_PREFIX) -> {
                                val relative = runCatching {
                                    JSONTokener(line.removePrefix(MEDIA_PREFIX)).nextValue() as? String
                                }.getOrNull()
                                if (relative != null && isValidRelativeMediaPath(relative)) {
                                    val batchToScan = synchronized(pendingScan) {
                                        pendingScan.add(File(storageRoot, relative).absolutePath)
                                        published.incrementAndGet()
                                        if (pendingScan.size >= SCAN_BATCH_SIZE) {
                                            ArrayList(pendingScan).also { pendingScan.clear() }
                                        } else {
                                            null
                                        }
                                    }
                                    if (batchToScan != null) {
                                        val completion = requestScanBatch(context, batchToScan)
                                        synchronized(scanCompletions) { scanCompletions.add(completion) }
                                    }
                                }
                            }

                            line.startsWith(RESULT_PREFIX) -> {
                                status.set(runCatching { JSONObject(line.removePrefix(RESULT_PREFIX)) }.getOrNull())
                            }
                        }
                    }
                )
            }
            val finalStatus = status.get()
            val finalPublished = published.get()
            val skippedDuplicates = finalStatus?.optInt("skipped", -1) ?: -1
            val reportedRestored = finalStatus?.optInt("restored", -1) ?: -1
            if (shouldCancel() || finalStatus?.optBoolean("cancelled") == true) {
                throw CancellationException("相册恢复已取消")
            }
            if (!result.isSuccess || finalStatus?.optBoolean("ok") != true ||
                finalPublished != reportedRestored || finalPublished + skippedDuplicates != files.size
            ) {
                val reason = finalStatus?.optString("error").orEmpty().takeIf { it.isNotBlank() }
                val suffix = if (reason != null) "：$reason" else ""
                val handledCount = finalPublished + skippedDuplicates.coerceAtLeast(0)
                throw IOException("Rust 相册恢复中断（已处理 $handledCount/${files.size} 个文件）$suffix")
            }
            return MediaRestoreReport(finalPublished, skippedDuplicates)
        } finally {
            val remainingPaths = synchronized(pendingScan) {
                ArrayList(pendingScan).also { pendingScan.clear() }
            }
            if (remainingPaths.isNotEmpty()) {
                val completion = requestScanBatch(context, remainingPaths)
                synchronized(scanCompletions) { scanCompletions.add(completion) }
            }
            val completionSnapshot = synchronized(scanCompletions) {
                ArrayList(scanCompletions).also { scanCompletions.clear() }
            }
            try {
                val scanCompleted = withContext(NonCancellable) {
                    awaitScanBatches(completionSnapshot)
                }
                if (!scanCompleted && completionSnapshot.isNotEmpty()) {
                    Log.w(TAG, "媒体扫描等待超时或部分文件未能完成索引")
                }
            } finally {
                taskDir.deleteRecursively()
            }
        }
    }

    /**
     * 等待文件复制期间已分批提交的扫描任务，避免文件恢复与系统媒体索引完全串行。
     *
     * @param completions 已启动扫描批次的异步完成句柄。
     * @return 所有扫描均收到非空媒体 URI 时返回 `true`；服务异常、单项失败或超时返回 `false`。
     * @throws CancellationException 当调用方协程被取消时传播；恢复清理阶段使用 `NonCancellable` 等待回调。
     */
    private suspend fun awaitScanBatches(completions: List<Deferred<Boolean>>): Boolean {
        if (completions.isEmpty()) return true
        val completed = withTimeoutOrNull(SCAN_WAIT_TIMEOUT_MS) {
            var allSucceeded = true
            completions.forEach { completion ->
                val batchSucceeded = completion.await()
                allSucceeded = batchSucceeded && allSucceeded
            }
            allSucceeded
        }
        return completed == true
    }

    /**
     * 校验特权进程回传的媒体相对路径是否安全，拒绝空段、越界段、反斜杠与空字符。
     *
     * @param relative 特权 CLI 回传的斜杠分隔相对路径。
     * @return 全部路径段均合法时返回 `true`。
     */
    internal fun isValidRelativeMediaPath(relative: String): Boolean =
        relative.isNotEmpty() && relative.split('/').all { segment ->
            segment.isNotEmpty() &&
                segment != "." &&
                segment != ".." &&
                segment.none { ch -> ch == '\\' || ch == '\u0000' }
        }

    /**
     * 在媒体恢复过程中提交单批媒体路径，异步等待由恢复收尾阶段统一处理。
     *
     * @param context 应用上下文，供扫描器访问系统媒体服务。
     * @param paths 当前批次的已发布绝对路径，调用方保证数量不超过 [SCAN_BATCH_SIZE]。
     * @return 扫描回调聚合结果句柄；扫描提交异常时句柄以 `false` 完成。
     */
    private fun requestScanBatch(context: Context, paths: List<String>): Deferred<Boolean> =
        startScanBatch(paths) { batch, onCompleted ->
            MediaScannerConnection.scanFile(
                context.applicationContext,
                batch,
                null
            ) { _, uri -> onCompleted(uri != null) }
        }

    /**
     * 提交单批路径并在线程安全的回调计数归零后恢复协程。
     *
     * @param paths 当前批次路径，仅用于确定应等待的回调数量。
     * @param startScan 接收路径数组和逐项完成回调的扫描提交函数；回调可在任意线程触发。
     * @return 全部回调报告成功时为 `true`；提交异常或任一回调报告失败时为 `false`。
     * @throws CancellationException 当等待协程被外层超时或主动取消时传播。
     */
    internal suspend fun awaitScanBatch(
        paths: List<String>,
        startScan: (Array<String>, (Boolean) -> Unit) -> Unit
    ): Boolean = startScanBatch(paths, startScan).await()

    /**
     * 启动扫描并聚合每个文件的完成结果，扫描线程可并发触发回调。
     *
     * @param paths 当前批次路径，仅用于确定应等待的回调数量。
     * @param startScan 接收路径数组和逐项完成回调的扫描提交函数。
     * @return 批次扫描结果句柄；提交异常时以 `false` 完成。
     */
    private fun startScanBatch(
        paths: List<String>,
        startScan: (Array<String>, (Boolean) -> Unit) -> Unit
    ): Deferred<Boolean> {
        if (paths.isEmpty()) return CompletableDeferred(true)
        // Android 可能在不同线程回调各文件，用原子计数和状态汇总避免提前结束或丢失失败结果。
        val remaining = AtomicInteger(paths.size)
        val allSucceeded = AtomicBoolean(true)
        val completion = CompletableDeferred<Boolean>()
        try {
            startScan(paths.toTypedArray()) { succeeded ->
                if (!succeeded) allSucceeded.set(false)
                if (remaining.decrementAndGet() == 0) {
                    completion.complete(allSucceeded.get())
                }
            }
        } catch (_: RuntimeException) {
            completion.complete(false)
        }
        return completion
    }
}
