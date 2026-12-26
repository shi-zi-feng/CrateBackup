package io.cratebackup.app.extended

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.os.Process
import android.os.SystemClock
import android.util.Log
import io.cratebackup.app.data.BackupPipelineRepository
import io.cratebackup.app.data.RootShellHelper
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * 表示 Root 目录恢复中途失败，但原生结果中已携带部分统计计数的异常。
 *
 * 继承自 [IOException] 以保持与现有调用方的异常契约兼容。
 *
 * @property counts 原生工具在终止前已确认的恢复、跳过与失败计数。
 * @param message 面向调用方的中文失败说明。
 */
internal class PartialRootRestoreException(
    val counts: UserFileBackup.RestoreCounts,
    message: String
) : IOException(message)

/**
 * 调用随 APK 分发的特权工具浏览与访问当前用户共享存储。路径校验和防覆盖写入由原生工具执行。
 */
internal object RootStorageFiles {
    /** 写入取消标志后等待特权工具协作退出的最长宽限时间（毫秒）。 */
    private const val CANCEL_GRACE_MS = 5_000L

    /** 单批提交给媒体扫描器的路径上限。 */
    private const val SCAN_BATCH_SIZE = 128

    /** 恢复完成后等待系统媒体扫描回调的总时限（毫秒），超时不回滚已发布文件。 */
    private const val SCAN_WAIT_TIMEOUT_MS = 120_000L

    /** 仅记录不含用户文件路径的扫描诊断标签。 */
    private const val TAG = "RootStorageFiles"

    /** 诊断日志中保留的 stderr 最大字符数，避免输出过长错误信息。 */
    private const val MAX_STDERR_CHARS = 160

    /**
     * 异步枚举共享存储指定目录的直属项目，不读取文件内容。
     *
     * @param context 应用上下文。
     * @param shell Root 命令执行器。
     * @param basePath 相对于共享存储根的目录路径，根目录用空字符串表示。
     * @return 可供用户单独勾选的项目，权限或 I/O 失败时抛出异常。
     */
    suspend fun list(
        context: Context,
        shell: RootShellHelper,
        basePath: String
    ): List<UserFileBackup.SourceDocument> {
        val request = JSONObject().put("operation", "list").put("basePath", basePath)
        val items = run(context, shell, request, 10_000) { false }
            .getJSONArray("items")
        return (0 until items.length()).map { index ->
            val entry = items.getJSONObject(index)
            val name = entry.getString("name")
            val mime = if (entry.getBoolean("directory")) "vnd.android.document/directory" else "application/octet-stream"
            UserFileBackup.SourceDocument(name, name, mime, entry.getLong("size"))
        }
    }

    /**
     * 将勾选项复制到应用私有暂存区。目录递归和取消处理在特权工具内进行。
     *
     * @param context 应用上下文。
     * @param shell Root 命令执行器。
     * @param payload 应用已创建的暂存目录。
     * @param basePath 用户确认的来源目录相对路径。
     * @param names 用户确认的直属项名称。
     * @param shouldCancel 可由进程轮询调用的取消检查。
     */
    suspend fun stage(
        context: Context,
        shell: RootShellHelper,
        payload: File,
        basePath: String,
        names: List<String>,
        shouldCancel: () -> Boolean
    ) {
        val request = JSONObject()
            .put("operation", "stage")
            .put("basePath", basePath)
            .put("payloadDir", payload.canonicalPath)
            .put("names", JSONArray(names))
        run(context, shell, request, 45 * 60_000L, shouldCancel = shouldCancel)
    }

    /**
     * 将此来源写回其已选的共享存储目录，并把已写入文件交给系统更新媒体索引。
     *
     * @param context 应用上下文。
     * @param shell Root 命令执行器。
     * @param payload 应用已验证的解包载荷。
     * @param basePath 来源目录相对路径。
     * @param entries 已验证的归档相对路径及类型。
     * @param shouldCancel 可由进程轮询调用的取消检查。
     * @return 已恢复、同名跳过及失败计数。
     */
    @Suppress("DEPRECATION")
    suspend fun restore(
        context: Context,
        shell: RootShellHelper,
        payload: File,
        basePath: String,
        entries: List<UserFileEntry>,
        shouldCancel: () -> Boolean
    ): UserFileBackup.RestoreCounts {
        val request = JSONObject()
            .put("operation", "restore")
            .put("basePath", basePath)
            .put("payloadDir", payload.canonicalPath)
            .put("entries", JSONArray().apply {
                entries.forEach {
                    put(JSONObject().put("path", it.path).put("directory", it.isDirectory))
                }
            })
        val status = run(
            context,
            shell,
            request,
            RootShellHelper.estimateRestoreTimeoutMs(listOf(payload)),
            shouldCancel = shouldCancel
        )
        val folder = File(Environment.getExternalStorageDirectory(), basePath)
        val safePaths = status.optJSONArray("paths")?.let(::filterSafeReturnedPaths).orEmpty()
        if (safePaths.isNotEmpty()) {
            // 与相册恢复链路保持一致：在受限超时内等待媒体索引回调，避免刚恢复的文件暂时不可见。
            val scanSucceeded = withContext(NonCancellable) {
                withTimeoutOrNull(SCAN_WAIT_TIMEOUT_MS) {
                    var allSucceeded = true
                    safePaths.chunked(SCAN_BATCH_SIZE).forEach { batch ->
                        val fullPaths = batch.map { File(folder, it).absolutePath }
                        val batchOk = RootMediaRestore.awaitScanBatch(fullPaths) { pathsToScan, onDone ->
                            MediaScannerConnection.scanFile(
                                context.applicationContext,
                                pathsToScan,
                                null
                            ) { _, uri -> onDone(uri != null) }
                        }
                        allSucceeded = batchOk && allSucceeded
                    }
                    allSucceeded
                } == true
            }
            if (!scanSucceeded) {
                Log.w(TAG, "Root 目录恢复后媒体扫描等待超时或部分文件未能完成索引")
            }
        }
        return UserFileBackup.RestoreCounts(status.getInt("restored"), status.getInt("skipped"), status.getInt("failed"))
    }

    /**
     * 过滤特权工具回传的相对路径，拒绝包含空段、`.`、`..`、反斜杠或空字符的非法条目。
     *
     * @param paths 原生 JSON 结果中的 `paths` 数组。
     * @return 可安全拼接至目标根目录后交给媒体扫描器的相对路径列表。
     */
    internal fun filterSafeReturnedPaths(paths: JSONArray): List<String> = buildList {
        for (index in 0 until paths.length()) {
            if (paths.isNull(index)) continue
            val relative = paths.opt(index) as? String ?: continue
            if (relative.isNotEmpty() && relative.split('/').all(UserFileManifest::isValidName)) {
                add(relative)
            }
        }
    }

    /**
     * 以 UTF-8 私有任务文件传递参数，避免将文件名写入命令行。优先协作取消，超出宽限期后终止进程。
     *
     * @param context 应用上下文，用于定位可执行文件和缓存目录。
     * @param shell Root 命令执行器。
     * @param request 不含外部目标路径的操作参数，会补全当前用户和取消标志。
     * @param timeoutMs 含特权进程启动在内的最长运行时间。
     * @param elapsedRealtimeMs 单调时钟函数（毫秒），默认使用 [SystemClock.elapsedRealtime]；供测试注入替身。
     * @param shouldCancel 可由进程轮询调用的取消检查。
     * @return 已验证成功的 JSON 结果。
     * @throws CancellationException 协程取消、调用方请求取消或特权工具报告 `cancelled=true` 时抛出。
     * @throws PartialRootRestoreException 特权工具失败但已携带部分恢复统计时抛出。
     * @throws IOException 进程执行失败、结果缺失或返回业务错误时抛出。
     */
    private suspend fun run(
        context: Context,
        shell: RootShellHelper,
        request: JSONObject,
        timeoutMs: Long,
        elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
        shouldCancel: () -> Boolean
    ): JSONObject {
        val cli = File(context.applicationInfo.nativeLibraryDir, BackupPipelineRepository.ROOT_CLI_BIN_NAME)
        check(cli.isFile && cli.canExecute())
        val coroutine = currentCoroutineContext()
        val workspace = Files.createTempDirectory(context.cacheDir.toPath(), "root-storage-").toFile()
        try {
            val cancelFlag = File(workspace, "cancel")
            request.put("userId", Process.myUid() / 100_000)
                .put("cancelFlagPath", cancelFlag.absolutePath)
            val file = File(workspace, "request.json")
            file.writeText(request.toString(), Charsets.UTF_8)
            val command = "exec ${RootShellHelper.quoteShellArg(cli.absolutePath)} " +
                "--root-files --request ${RootShellHelper.quoteShellArg(file.absolutePath)}"
            // 使用原子长整型保证跨线程可见性，-1L 哨兵避免单调时钟为 0ms 时重复初始化。
            val cancelAt = AtomicLong(-1L)
            val result = withContext(NonCancellable) {
                shell.execSu(
                    command,
                    timeoutMs,
                    cancelCheck = {
                        if (coroutine.isActive && !shouldCancel()) {
                            false
                        } else {
                            val now = elapsedRealtimeMs()
                            if (cancelAt.compareAndSet(-1L, now)) {
                                !runCatching { cancelFlag.isFile || cancelFlag.createNewFile() }.getOrDefault(false)
                            } else {
                                now - cancelAt.get() >= CANCEL_GRACE_MS
                            }
                        }
                    }
                )
            }
            if (!coroutine.isActive || shouldCancel()) throw CancellationException("已取消 Root 目录操作")
            val status = parseResultStatus(result.stdout)
            if (status?.optBoolean("cancelled") == true) {
                throw CancellationException("已取消 Root 目录操作")
            }
            if (!result.isSuccess || status == null) {
                val stderrHint = sanitizeStderr(result.stderr)
                val detail = when {
                    stderrHint.isNotEmpty() -> "：$stderrHint"
                    !result.isSuccess -> "（退出码 ${result.exitCode}）"
                    else -> ""
                }
                throw IOException("无法访问 Root 选择的目录$detail")
            }
            if (!status.optBoolean("ok")) {
                val reason = status.optString("error").trim().takeIf { it.isNotEmpty() }
                    ?: sanitizeStderr(result.stderr).takeIf { it.isNotEmpty() }
                val detail = if (reason != null) "：$reason" else ""
                val partialCounts = extractPartialCounts(status)
                if (partialCounts != null) {
                    throw PartialRootRestoreException(partialCounts, "Root 目录读写失败$detail")
                }
                throw IOException("Root 目录读写失败$detail")
            }
            return status
        } finally {
            workspace.deleteRecursively()
        }
    }

    /**
     * 从特权进程标准输出中解析最后一条 `@@RESULT:` JSON 状态对象。
     *
     * @param stdout 特权进程完整标准输出。
     * @return 解析成功的状态对象；缺失或格式损坏时返回 `null`。
     */
    internal fun parseResultStatus(stdout: String): JSONObject? {
        val statusLine = stdout.lineSequence().lastOrNull { it.startsWith("@@RESULT:") } ?: return null
        return runCatching { JSONObject(statusLine.removePrefix("@@RESULT:")) }.getOrNull()
    }

    /**
     * 当失败响应包含恢复统计字段时提取部分结果，便于调用方如实报告已完成与失败条目数。
     *
     * @param status 特权工具返回的结果 JSON。
     * @return 含部分计数时返回 [UserFileBackup.RestoreCounts]，否则返回 `null`。
     */
    internal fun extractPartialCounts(status: JSONObject): UserFileBackup.RestoreCounts? {
        if (!status.has("restored") && !status.has("skipped") && !status.has("failed")) return null
        return UserFileBackup.RestoreCounts(
            restored = status.optInt("restored", 0).coerceAtLeast(0),
            skipped = status.optInt("skipped", 0).coerceAtLeast(0),
            failed = status.optInt("failed", 0).coerceAtLeast(0)
        )
    }

    /**
     * 将 stderr 收敛为单行有限长度摘要，避免冗长诊断污染错误提示。
     *
     * @param stderr 特权进程标准错误输出。
     * @return 清理后的单行摘要；为空时返回空字符串。
     */
    internal fun sanitizeStderr(stderr: String): String =
        stderr.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.take(MAX_STDERR_CHARS)
            .orEmpty()
}
