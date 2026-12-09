package io.cratebackup.app.data

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Storage Access Framework (SAF) 归档镜像同步助手。
 *
 * 当用户在引导页或设置中通过 `OpenDocumentTree` 选定了外部目录树 URI 时，
 * 在 Rust 原生引擎完成本地原子归档写入后，由本类将归档副本流式拷贝至 SAF 目标目录，
 * 并在权限失效或空间不足时安全降级（不破坏本地已完成的归档）。
 *
 * @property context 应用上下文，用于访问 [android.content.ContentResolver]。
 */
class SafMirrorHelper(private val context: Context) {

    /**
     * 将本地归档文件复制到指定的 SAF 目录树 URI 中。
     *
     * @param localArchiveFile 已生成的本地归档文件。
     * @param treeUriString 用户授权的 SAF 目录树 URI 字符串。
     * @return 复制成功返回 `true`，若 URI 无效、权限过期或写入失败返回 `false`。
     */
    suspend fun mirrorArchiveToTree(
        localArchiveFile: File,
        treeUriString: String?
    ): Boolean = withContext(Dispatchers.IO) {
        if (treeUriString.isNullOrBlank() || !localArchiveFile.exists()) return@withContext false
        try {
            val treeUri = Uri.parse(treeUriString)
            val treeDir = DocumentFile.fromTreeUri(context, treeUri) ?: return@withContext false
            if (!treeDir.canWrite()) return@withContext false

            val targetName = localArchiveFile.name
            treeDir.findFile(targetName)?.delete()
            val destDoc = treeDir.createFile("application/octet-stream", targetName)
                ?: return@withContext false

            context.contentResolver.openOutputStream(destDoc.uri, "w")?.use { output ->
                FileInputStream(localArchiveFile).use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            } ?: return@withContext false

            true
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        private const val DEFAULT_BUFFER_SIZE = 64 * 1024
    }
}
