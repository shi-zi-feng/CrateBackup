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
                    val docSize = document.length()
                    val docModified = document.lastModified()
                    // 将文档 URI、长度与修改时间组合为源指纹，避免同名同长度的更新被旧缓存误命中。
                    val sourceFingerprint = if (docModified > 0L) {
                        "${document.uri}|$docSize|$docModified".sha256Hex()
                    } else {
                        null
                    }
                    SafArchiveImportSupport.copyArchive(
                        name = name,
                        expectedSizeBytes = docSize,
                        destinationDirectory = sourceCacheDir,
                        shouldCancel = { !activeContext.isActive },
                        sourceFingerprint = sourceFingerprint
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
     * 将本地归档文件安全镜像复制到指定的 SAF 目录树 URI 中。
     *
     * 采用“先写临时文档并校验字节数 -> 将旧镜像重命名为备份 -> 重命名临时文档为目标名 -> 删除旧备份”的两阶段替换流程，
     * 流式复制和文档更新在 IO 协程执行，发布前发生读写失败或取消时回滚旧镜像并清理临时文档。
     *
     * @param localArchiveFile 已生成的本地归档文件。
     * @param treeUriString 用户授权的 SAF 目录树 URI 字符串。
     * @param cancelCheck IO 线程轮询的取消信号，用于同步 JNI 或 Root 的协作取消状态。
     * @return 复制并替换成功返回 `true`，文件无效、权限过期、镜像发布前检测到取消标记或 I/O 失败时返回 `false`，协程取消向上传播。
     */
    suspend fun mirrorArchiveToTree(
        localArchiveFile: File,
        treeUriString: String?,
        cancelCheck: () -> Boolean = { false }
    ): Boolean = withContext(Dispatchers.IO) {
        if (treeUriString.isNullOrBlank() || !localArchiveFile.isFile) return@withContext false
        val activeContext = coroutineContext
        var tempDoc: DocumentFile? = null
        var existingDoc: DocumentFile? = null
        var existingRenamedToBackup = false
        var succeeded = false
        val targetName = localArchiveFile.name
        try {
            activeContext.ensureActive()
            val treeUri = Uri.parse(treeUriString)
            val treeDir = DocumentFile.fromTreeUri(context, treeUri) ?: return@withContext false
            if (!treeDir.canWrite()) return@withContext false

            val expectedSize = localArchiveFile.length()
            if (expectedSize <= 0L || cancelCheck()) return@withContext false
            existingDoc = treeDir.findFile(targetName)
            val stamp = System.nanoTime()
            val tempName = "${targetName}.${stamp}.tmp"
            val created = treeDir.createFile("application/octet-stream", tempName)
                ?: return@withContext false
            tempDoc = created

            var totalWritten = 0L
            val output = context.contentResolver.openOutputStream(created.uri, "w")
                ?: return@withContext false
            output.use { stream ->
                FileInputStream(localArchiveFile).use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        activeContext.ensureActive()
                        if (cancelCheck()) return@withContext false
                        val read = input.read(buffer)
                        if (read < 0) break
                        stream.write(buffer, 0, read)
                        totalWritten += read
                    }
                    stream.flush()
                }
            }
            if (totalWritten != expectedSize) {
                return@withContext false
            }
            val reportedSize = created.length()
            if (reportedSize > 0L && reportedSize != expectedSize) {
                return@withContext false
            }
            activeContext.ensureActive()
            if (cancelCheck()) return@withContext false

            // 先把旧镜像改名留作回滚备份，再把已校验的临时文档改名为正式目标名，避免提前删除导致数据丢失。
            val oldDoc = existingDoc
            if (oldDoc != null) {
                val backupName = "${targetName}.${stamp}.bak"
                if (!oldDoc.renameTo(backupName)) {
                    return@withContext false
                }
                existingRenamedToBackup = true
            }
            // 提供方可能在旧文档改名期间收到取消，也可能自动调整新文档名称。
            activeContext.ensureActive()
            if (cancelCheck() || !created.renameTo(targetName) || created.name != targetName) {
                return@withContext false
            }
            succeeded = true
            if (existingRenamedToBackup) {
                runCatching { oldDoc?.delete() }
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        } finally {
            if (!succeeded) {
                // 先腾出目标名，避免提供方在文件改名后报告失败阻塞旧镜像回滚。
                runCatching { tempDoc?.delete() }
                if (existingRenamedToBackup) {
                    runCatching { existingDoc?.renameTo(targetName) }
                }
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
     * 当调用方提供 [sourceFingerprint] 时，缓存复用必须同时校验文件长度与配套 UTF-8 指纹元数据，
     * 防止远端文件被同长度的新内容覆盖后仍误用旧缓存；未提供指纹时保持向后兼容的长度匹配策略。
     *
     * @param name SAF 文档显示名。
     * @param expectedSizeBytes SAF 提供的文件长度；未知时为非正数。
     * @param destinationDirectory 当前授权目录对应的私有缓存目录。
     * @param shouldCancel 可选取消判断回调。
     * @param sourceFingerprint 可选的 SAF 源文档指纹（如 URI + 大小 + 修改时间摘要）。
     * @param openInput 打开 SAF 输入流的惰性回调。
     * @return 成功缓存的归档文件；名称、长度或 I/O 无效时返回 null。
     */
    fun copyArchive(
        name: String,
        expectedSizeBytes: Long,
        destinationDirectory: File,
        shouldCancel: () -> Boolean = { false },
        sourceFingerprint: String? = null,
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
        val metaFile = File(destinationDirectory, ".$name.meta")
        if (canReuseCachedArchive(destination, metaFile, expectedSizeBytes, sourceFingerprint)) {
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
            moveAtomically(temporary, destination)
            if (!sourceFingerprint.isNullOrBlank()) {
                writeCacheMeta(metaFile, expectedSizeBytes.takeIf { it > 0 } ?: destination.length(), sourceFingerprint)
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

    /**
     * 判断现有本地缓存文件是否满足复用条件。
     *
     * @param destination 本地缓存归档文件。
     * @param metaFile 与归档配套的指纹元数据文件。
     * @param expectedSizeBytes 预期文件大小。
     * @param sourceFingerprint 源文档指纹；非空时必须与元数据文件一致才允许复用。
     * @return 允许复用返回 `true`，需要重新复制返回 `false`。
     */
    private fun canReuseCachedArchive(
        destination: File,
        metaFile: File,
        expectedSizeBytes: Long,
        sourceFingerprint: String?
    ): Boolean {
        if (!destination.isFile || !destination.canRead() || expectedSizeBytes <= 0L) {
            return false
        }
        if (destination.length() != expectedSizeBytes) {
            return false
        }
        if (sourceFingerprint.isNullOrBlank()) {
            return true
        }
        if (!metaFile.isFile) return false
        val expectedMeta = "$expectedSizeBytes|$sourceFingerprint"
        return runCatching { metaFile.readText(Charsets.UTF_8) == expectedMeta }.getOrDefault(false)
    }

    /**
     * 原子写入缓存指纹元数据；失败时删除旧元数据以免后续误命中过期缓存。
     *
     * @param metaFile 目标元数据文件。
     * @param sizeBytes 已校验的归档字节长度。
     * @param sourceFingerprint 源文档指纹字符串。
     */
    private fun writeCacheMeta(metaFile: File, sizeBytes: Long, sourceFingerprint: String) {
        val metaTmp = File(metaFile.parentFile, "${metaFile.name}.${System.nanoTime()}.tmp")
        var moved = false
        try {
            FileOutputStream(metaTmp).use { output ->
                output.write("$sizeBytes|$sourceFingerprint".toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            moveAtomically(metaTmp, metaFile)
            moved = true
        } catch (_: Exception) {
            // 元数据写入失败时主动删除旧元数据，宁可下次重拉也不误信过期指纹。
            runCatching { metaFile.delete() }
        } finally {
            if (!moved) {
                runCatching { metaTmp.delete() }
            }
        }
    }

    /**
     * 将临时文件原子覆盖移动到目标路径；文件系统不支持 `ATOMIC_MOVE` 时降级为 `REPLACE_EXISTING`。
     *
     * @param source 临时源文件。
     * @param target 目标正式文件。
     */
    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            // 部分文件系统不支持原子重命名标记，降级为普通覆盖移动。
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }
}
