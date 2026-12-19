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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
        val published = AtomicInteger(0)
        val status = AtomicReference<JSONObject?>(null)
        val cancelFlagCreatedAtMs = AtomicLong(0L)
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
                                val now = System.currentTimeMillis()
                                val first = cancelFlagCreatedAtMs.compareAndSet(0L, now)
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
                                if (relative != null && relative.split('/').all { it.isNotEmpty() && it != "." && it != ".." }) {
                                    val batchToScan = synchronized(pendingScan) {
                                        pendingScan.add(File(storageRoot, relative).absolutePath)
                                        published.incrementAndGet()
                                        if (pendingScan.size >= SCAN_BATCH_SIZE) {
                                            ArrayList(pendingScan).also { pendingScan.clear() }
                                        } else {
                                            null
                                        }
                                    }
                                    if (batchToScan != null) scanBatch(context, batchToScan)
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
            if (shouldCancel() || finalStatus?.optBoolean("cancelled") == true) {
                throw CancellationException("相册恢复已取消")
            }
            if (!result.isSuccess || finalStatus?.optBoolean("ok") != true || finalPublished != files.size) {
                val reason = finalStatus?.optString("error").orEmpty().takeIf { it.isNotBlank() }
                val suffix = if (reason != null) "：$reason" else ""
                throw IOException("Rust 相册恢复中断（已写入 $finalPublished/${files.size} 个文件）$suffix")
            }
            return finalPublished
        } finally {
            val remaining = synchronized(pendingScan) {
                ArrayList(pendingScan).also { pendingScan.clear() }
            }
            scanBatch(context, remaining)
            taskDir.deleteRecursively()
        }
    }

    /**
     * 将已完成的一批全路径异步交给系统媒体扫描器。
     *
     * @param context 应用上下文，供扫描器绑定到系统媒体服务。
     * @param paths 已从缓冲队列快照出的待扫描绝对路径列表。
     */
    private fun scanBatch(context: Context, paths: List<String>) {
        if (paths.isEmpty()) return
        runCatching { MediaScannerConnection.scanFile(context.applicationContext, paths.toTypedArray(), null, null) }
    }
}
