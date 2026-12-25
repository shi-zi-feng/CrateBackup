package io.cratebackup.app.extended

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.os.Process
import io.cratebackup.app.data.BackupPipelineRepository
import io.cratebackup.app.data.RootShellHelper
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 调用随 APK 分发的特权工具浏览与访问当前用户共享存储。路径校验和防覆盖写入由原生工具执行。
 */
internal object RootStorageFiles {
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
        run(context, shell, request, 45 * 60_000L, shouldCancel)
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
        val status = run(context, shell, request, RootShellHelper.estimateRestoreTimeoutMs(listOf(payload)), shouldCancel)
        val folder = File(Environment.getExternalStorageDirectory(), basePath)
        val paths = status.getJSONArray("paths")
        (0 until paths.length()).chunked(128).forEach { indices ->
            val pathsToScan = indices.map { File(folder, paths.getString(it)).absolutePath }.toTypedArray()
            runCatching { MediaScannerConnection.scanFile(context, pathsToScan, null, null) }
        }
        return UserFileBackup.RestoreCounts(status.getInt("restored"), status.getInt("skipped"), status.getInt("failed"))
    }

    /**
     * 以 UTF-8 私有任务文件传递参数，避免将文件名写入命令行。优先协作取消，超出宽限期后终止进程。
     *
     * @param context 应用上下文，用于定位可执行文件和缓存目录。
     * @param shell Root 命令执行器。
     * @param request 不含外部目标路径的操作参数，会补全当前用户和取消标志。
     * @param timeoutMs 含特权进程启动在内的最长运行时间。
     * @param shouldCancel 可由进程轮询调用的取消检查。
     * @return 已验证成功的 JSON 结果。
     */
    private suspend fun run(
        context: Context,
        shell: RootShellHelper,
        request: JSONObject,
        timeoutMs: Long,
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
            var cancelAt = 0L
            val result = withContext(NonCancellable) {
                shell.execSu(
                    command,
                    timeoutMs,
                    cancelCheck = {
                        if (coroutine.isActive && !shouldCancel()) {
                            false
                        } else if (cancelAt == 0L) {
                            cancelAt = android.os.SystemClock.elapsedRealtime()
                            !runCatching { cancelFlag.createNewFile() || cancelFlag.isFile }.getOrDefault(false)
                        } else {
                            android.os.SystemClock.elapsedRealtime() - cancelAt >= 5_000L
                        }
                    }
                )
            }
            if (!coroutine.isActive || shouldCancel()) throw CancellationException("已取消下载目录操作")
            val statusLine = result.stdout.lineSequence().lastOrNull { it.startsWith("@@RESULT:") }
            if (!result.isSuccess || statusLine == null) throw IOException("无法访问 Root 选择的目录")
            val status = JSONObject(statusLine.removePrefix("@@RESULT:"))
            if (!status.optBoolean("ok")) throw IOException("Root 目录读写失败")
            return status
        } finally {
            workspace.deleteRecursively()
        }
    }
}
