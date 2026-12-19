package io.cratebackup.app.extended

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.os.Process
import io.cratebackup.app.data.BackupPipelineRepository
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.domain.MediaKind
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 将所选相册文件交给 Rust 特权进程落盘，并将它已发布的路径通知 Android 媒体扫描器。
 */
internal object RootMediaRestore {
    /** 单次提交给媒体扫描器的最大路径数，避免一次排入过多扫描任务。 */
    private const val SCAN_BATCH_SIZE = 128

    /** 特权进程逐个输出已完成文件的 JSON 字符串所用的前缀。 */
    private const val MEDIA_PREFIX = "@@MEDIA:"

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
     * @return Rust 已发布的文件数，重名文件以实际新名称申请异步扫描。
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
        shouldCancel: () -> Boolean
    ): Int {
        val cli = File(context.applicationInfo.nativeLibraryDir, BackupPipelineRepository.ROOT_CLI_BIN_NAME)
        if (!cli.isFile || !cli.canExecute()) throw IOException("Rust 相册恢复组件不可用")
        val storageRoot = Environment.getExternalStorageDirectory()
        val taskDir = Files.createTempDirectory(context.cacheDir.toPath(), "media-restore-").toFile()
        val cancelFlag = File(taskDir, "cancel")
        val pendingScan = ArrayList<String>(SCAN_BATCH_SIZE)
        var published = 0
        var status: JSONObject? = null
        try {
            // 主用户的数据目录可能经系统符号链接映射，仅解析备份根目录，归档载荷由 Rust 逐段检查。
            val backupDir = source.parentFile?.parentFile?.parentFile?.canonicalFile
                ?: throw IOException("相册载荷目录无效")
            val sourcePath = File(backupDir, "extended/gallery/" + kind.archiveSubDir)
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
            // 即使父协程被取消，也等待 Rust 处理标志并清理未完成文件，再释放任务目录。
            val result = withContext(NonCancellable) {
                rootShellHelper.execSu(
                    command = command,
                    timeoutMs = 1_800_000L,
                    cancelCheck = {
                        shouldCancel() && !runCatching { cancelFlag.exists() || cancelFlag.createNewFile() }
                            .getOrDefault(false)
                    },
                    onStdoutLine = { line ->
                        when {
                            line.startsWith(MEDIA_PREFIX) -> {
                                val relative = runCatching {
                                    JSONTokener(line.removePrefix(MEDIA_PREFIX)).nextValue() as? String
                                }.getOrNull()
                                if (relative != null && relative.split('/').all { it.isNotEmpty() && it != "." && it != ".." }) {
                                    pendingScan.add(File(storageRoot, relative).absolutePath)
                                    published++
                                    if (pendingScan.size >= SCAN_BATCH_SIZE) scan(context, pendingScan)
                                }
                            }

                            line.startsWith(RESULT_PREFIX) -> {
                                status = runCatching { JSONObject(line.removePrefix(RESULT_PREFIX)) }.getOrNull()
                            }
                        }
                    }
                )
            }
            if (shouldCancel() || status?.optBoolean("cancelled") == true) {
                throw CancellationException("相册恢复已取消")
            }
            if (!result.isSuccess || status?.optBoolean("ok") != true || published != files.size) {
                throw IOException("Rust 相册恢复中断（已写入 $published/" + files.size + " 个文件）")
            }
            return published
        } finally {
            scan(context, pendingScan)
            taskDir.deleteRecursively()
        }
    }

    /**
     * 将已完成的一批全路径异步交给系统媒体扫描器并清空本批。
     *
     * @param context 应用上下文，供扫描器绑定到系统媒体服务。
     * @param paths 由当前读取线程持有、可清空的路径列表。
     * @return 无返回值，系统服务异常时保留已发布的相册文件。
     */
    private fun scan(context: Context, paths: MutableList<String>) {
        if (paths.isEmpty()) return
        runCatching { MediaScannerConnection.scanFile(context.applicationContext, paths.toTypedArray(), null, null) }
        paths.clear()
    }
}
