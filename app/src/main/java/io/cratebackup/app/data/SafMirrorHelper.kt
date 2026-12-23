package io.cratebackup.app.data

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Storage Access Framework (SAF) 归档导入与镜像同步助手。
 *
 * 当用户在引导页或设置中通过 `OpenDocumentTree` 选定了外部目录树 URI 时，
 * 支持从用户授权的 SAF 目录将归档缓存到应用私有目录，也支持把本地归档流式镜像至 SAF 目标目录。
 * 所有操作均在 IO 调度器执行；权限失效或空间不足时跳过对应文件，不修改有效的本地归档。
 *
 * @property context 应用上下文，用于访问 [android.content.ContentResolver]。
 */
class SafMirrorHelper(private val context: Context) {

    /**
     * 将 SAF 目录树中的备份归档缓存到应用私有目录，供 Rust 文件接口校验和还原。
     *
     * @param treeUriString 用户通过系统文件选择器授权的目录树 URI；授权失效时返回空列表。
     * @param importRoot 应用私有缓存根目录；按目录树 URI 的摘要分隔来源并保留原文件名。
     * @param shouldSkip 可选跳过谓词，按 `(文档名, 文件长度)` 跳过本地主目录已存在的归档，避免重复复制与双份索引。
     * @return 成功缓存的归档文件；单个文件读取失败时跳过该文件，其余文件继续处理。
     */
    suspend fun importArchivesFromTree(
        treeUriString: String?,
        importRoot: File,
        shouldSkip: (name: String, sizeBytes: Long) -> Boolean = { _, _ -> false }
    ): List<File> = withContext(Dispatchers.IO) {
        if (treeUriString.isNullOrBlank()) return@withContext emptyList()
        val activeContext = coroutineContext
        try {
            val treeUri = Uri.parse(treeUriString)
            val treeDir = DocumentFile.fromTreeUri(context, treeUri)
                ?: return@withContext emptyList()
            val sourceFiles = runCatching { treeDir.listFiles().asList() }
                .getOrDefault(emptyList())
                .filter { document ->
                    val name = document.name
                    document.isFile &&
                        name?.isSafeArchiveName() == true &&
                        !shouldSkip(name, document.length())
                }
            val sourceCacheDir = File(importRoot, treeUriString.sha256Hex())
            if (!sourceCacheDir.exists() && !sourceCacheDir.mkdirs()) {
                return@withContext emptyList()
            }
            sourceFiles.mapNotNull { document ->
                activeContext.ensureActive()
                try {
                    val name = document.name ?: return@mapNotNull null
                    SafArchiveImportSupport.copyArchive(
                        name = name,
                        expectedSizeBytes = document.length(),
                        destinationDirectory = sourceCacheDir,
                        shouldCancel = { !activeContext.isActive }
                    ) {
                        context.contentResolver.openInputStream(document.uri)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 将本地归档文件复制到指定的 SAF 目录树 URI 中。
     *
     * 写入失败或实际写入字节数与源文件不一致时会主动删除残留的半成品文档，
     * 防止损坏镜像在后续扫描时被误导入为「校验异常」归档。
     *
     * @param localArchiveFile 已生成的本地归档文件。
     * @param treeUriString 用户授权的 SAF 目录树 URI 字符串。
     * @return 复制成功且长度完整返回 `true`，若 URI 无效、权限过期或写入失败返回 `false`。
     */
    suspend fun mirrorArchiveToTree(
        localArchiveFile: File,
        treeUriString: String?
    ): Boolean = withContext(Dispatchers.IO) {
        if (treeUriString.isNullOrBlank() || !localArchiveFile.exists()) return@withContext false
        var destDoc: DocumentFile? = null
        var succeeded = false
        try {
            val treeUri = Uri.parse(treeUriString)
            val treeDir = DocumentFile.fromTreeUri(context, treeUri) ?: return@withContext false
            if (!treeDir.canWrite()) return@withContext false

            val expectedSize = localArchiveFile.length()
            val targetName = localArchiveFile.name
            treeDir.findFile(targetName)?.delete()
            val created = treeDir.createFile("application/octet-stream", targetName)
                ?: return@withContext false
            destDoc = created

            var totalWritten = 0L
            val output = context.contentResolver.openOutputStream(created.uri, "w")
                ?: return@withContext false
            output.use { stream ->
                FileInputStream(localArchiveFile).use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        stream.write(buffer, 0, read)
                        totalWritten += read
                    }
                    stream.flush()
                }
            }
            if (expectedSize >= 0L && totalWritten != expectedSize) {
                return@withContext false
            }
            succeeded = true
            true
        } catch (_: Throwable) {
            false
        } finally {
            // 仅在创建了目标文档但未完整写入成功时删除半成品，避免 SAF 目录残留截断损坏的归档。
            if (!succeeded) {
                runCatching { destDoc?.delete() }
            }
        }
    }

    companion object {
        private const val DEFAULT_BUFFER_SIZE = 64 * 1024

        /**
         * 检查文档名是否为无路径分隔符的 .cbak 文件名。
         *
         * @return 文件名安全且扩展名匹配时返回 true。
         */
        private fun String.isSafeArchiveName(): Boolean =
            isNotBlank() &&
                this != "." &&
                this != ".." &&
                '/' !in this &&
                '\\' !in this &&
                substringAfterLast('.', "").equals("cbak", ignoreCase = true)

        /**
         * 为目录树 URI 生成稳定的十六进制摘要，避免把 URI 原文写入文件路径。
         *
         * @return URI UTF-8 字节的 SHA-256 小写十六进制字符串。
         */
        private fun String.sha256Hex(): String =
            MessageDigest.getInstance("SHA-256")
                .digest(toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(Locale.ROOT, byte) }
    }
}

/**
 * 为原生归档接口准备 SAF 文件副本，并在复制完成后原子落盘。
 */
internal object SafArchiveImportSupport {

    /**
     * 将 SAF 输入流复制为应用可直接访问的本地 .cbak 文件。
     *
     * @param name SAF 文档显示名。
     * @param expectedSizeBytes SAF 提供的文件长度；未知时为非正数。
     * @param destinationDirectory 当前授权目录对应的私有缓存目录。
     * @param openInput 打开 SAF 输入流的惰性回调。
     * @return 成功缓存的归档文件；名称、长度或 I/O 无效时返回 null。
     */
    fun copyArchive(
        name: String,
        expectedSizeBytes: Long,
        destinationDirectory: File,
        shouldCancel: () -> Boolean = { false },
        openInput: () -> InputStream?
    ): File? {
        if (
            name.isBlank() ||
            name == "." ||
            name == ".." ||
            '/' in name ||
            '\\' in name ||
            !name.substringAfterLast('.', "").equals("cbak", ignoreCase = true) ||
            !destinationDirectory.isDirectory
        ) {
            return null
        }

        val destination = File(destinationDirectory, name)
        if (destination.isFile && expectedSizeBytes > 0 && destination.length() == expectedSizeBytes) {
            return destination
        }

        val temporary = File(destinationDirectory, "." + name + "." + System.nanoTime() + ".tmp")
        return try {
            val input = openInput() ?: return null
            input.use { source ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (shouldCancel()) throw CancellationException("SAF 归档导入已取消")
                        val count = source.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            if (expectedSizeBytes > 0 && temporary.length() != expectedSizeBytes) {
                return null
            }
            try {
                Files.move(
                    temporary.toPath(),
                    destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                // 部分文件系统不支持原子重命名标记，降级为普通覆盖移动。
                Files.move(
                    temporary.toPath(),
                    destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            destination
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } finally {
            temporary.delete()
        }
    }
}
