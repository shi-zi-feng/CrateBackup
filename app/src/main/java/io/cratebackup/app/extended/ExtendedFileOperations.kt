package io.cratebackup.app.extended

import io.cratebackup.app.domain.MediaKind
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * 录音目录中的文件归类枚举，用于恢复时将音频与非音频附件路由至不同公共媒体目录。
 */
internal enum class RecordingFileKind {
    /** 音频文件（恢复至 `Music/CrateBackup/Recordings`）。 */
    AUDIO,

    /** 非音频附件（恢复至 `Download/CrateBackup/RecordingAttachments`）。 */
    ATTACHMENT
}

/**
 * 供扩展归档导入器、媒体扫描器与 JVM 回归测试共用的纯文件、路径规范化与 MIME 工具函数集合。
 */
internal object ExtendedFileOperations {
    /**
     * 流式复制使用的固定缓冲区大小（64 KiB）。
     */
    const val COPY_BUFFER_BYTES: Int = 64 * 1024

    /**
     * 常见相册照片文件扩展名集合（小写、不含前导点号）。
     */
    private val PHOTO_EXTENSIONS: Set<String> = setOf(
        "jpg", "jpeg", "png", "webp", "heic", "heif", "gif",
        "bmp", "dng", "raw", "arw", "cr2", "nef", "avif", "tif", "tiff"
    )

    /**
     * 常见相册视频文件扩展名集合（小写、不含前导点号）。
     */
    private val VIDEO_EXTENSIONS: Set<String> = setOf(
        "mp4", "mkv", "mov", "avi", "3gp", "3gpp", "webm",
        "m4v", "ts", "mts", "m2ts", "flv", "wmv", "mpeg", "mpg"
    )

    /**
     * 清理单个文件名或目录段中的路径分隔符与空字符，防止目录穿越。
     *
     * @param name 原始文件名或目录名。
     * @return 安全的单段名称；若为空白或 `.`/`..` 则返回 `"unnamed"`。
     */
    fun safeSegment(name: String?): String {
        val cleaned = name.orEmpty()
            .replace('/', '_')
            .replace('\\', '_')
            .filterNot { it == '\u0000' }
        return cleaned.takeUnless { it.isBlank() || it == "." || it == ".." } ?: "unnamed"
    }

    /**
     * 将任意相对路径拆分为安全的路径段列表，自动剔除空段、`.` 与 `..`。
     *
     * @param path 原始相对路径字符串。
     * @return 安全路径段列表。
     */
    fun safeSegments(path: String): List<String> = path
        .replace('\\', '/')
        .split('/')
        .filter { it.isNotBlank() && it != "." && it != ".." }
        .map(::safeSegment)

    /**
     * 将 MediaStore `RELATIVE_PATH` 或文件系统相对路径规范化为统一的斜杠路径。
     *
     * 规范化结果不包含首尾斜杠与穿越段（如 `"DCIM/Camera/"` -> `"DCIM/Camera"`，根目录为 `""`）。
     *
     * @param rawPath 原始相对路径。
     * @return 规范化后的相对文件夹路径。
     */
    fun normalizeRelativeFolderPath(rawPath: String?): String {
        if (rawPath.isNullOrBlank()) return ""
        return safeSegments(rawPath).joinToString("/")
    }

    /**
     * 从规范化相对路径或媒体库 `BUCKET_DISPLAY_NAME` 提取面向用户的文件夹展示名称。
     *
     * @param normalizedRelativePath 已规范化的相对路径（如 `"DCIM/Camera"`）。
     * @param fallbackBucketName 可选的 MediaStore 桶展示名兜底。
     * @return 可读文件夹名称（如 `"Camera"`；两者均为空时返回 `"根目录"`）。
     */
    fun extractFolderDisplayName(
        normalizedRelativePath: String,
        fallbackBucketName: String? = null
    ): String {
        val lastSegment = normalizedRelativePath.substringAfterLast('/', "").trim()
        if (lastSegment.isNotEmpty()) return lastSegment
        val bucket = fallbackBucketName?.trim().orEmpty()
        if (bucket.isNotEmpty()) return bucket
        return "根目录"
    }

    /**
     * 判断文件名扩展名是否属于常见照片格式。
     *
     * @param fileName 文件名。
     * @return 为常见照片格式返回 `true`，否则返回 `false`。
     */
    fun isPhotoFileName(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext.isNotEmpty() && ext in PHOTO_EXTENSIONS
    }

    /**
     * 判断文件名扩展名是否属于常见视频格式。
     *
     * @param fileName 文件名。
     * @return 为常见视频格式返回 `true`，否则返回 `false`。
     */
    fun isVideoFileName(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext.isNotEmpty() && ext in VIDEO_EXTENSIONS
    }

    /**
     * 返回指定 [MediaKind] 对应的受支持文件扩展名列表（小写、不含前导点号、稳定排序），
     * 供 Root 直读原生打包 CLI 作为目录递归过滤条件（`includeExtensions`）复用。
     *
     * @param kind 目标媒体分类（照片或视频）。
     * @return 排序后的小写扩展名列表。
     */
    fun extensionsFor(kind: MediaKind): List<String> = when (kind) {
        MediaKind.PHOTOS -> PHOTO_EXTENSIONS.sorted()
        MediaKind.VIDEOS -> VIDEO_EXTENSIONS.sorted()
    }

    /**
     * 判断文件名是否匹配指定的 [MediaKind] 媒体分类。
     *
     * @param fileName 文件名。
     * @param kind 目标媒体分类（照片或视频）。
     * @return 匹配返回 `true`，否则返回 `false`。
     */
    fun matchesMediaKind(fileName: String, kind: MediaKind): Boolean = when (kind) {
        MediaKind.PHOTOS -> isPhotoFileName(fileName)
        MediaKind.VIDEOS -> isVideoFileName(fileName)
    }

    /**
     * 判断指定相对路径是否命中用户的相册文件夹勾选范围。
     *
     * 规则如下：
     * 1. 若显式传入 [selectedFolders]（非 `null`），则必须严格在 [selectedFolders] 集合中（空集合表示全部不选）；
     * 2. 若 [selectedFolders] 为 `null`，则采用排除集模式：只要不在 [excludedFolders] 中即视为选中。
     *
     * @param rawRelativePath 原始相对文件夹路径。
     * @param selectedFolders 可选的显式白名单文件夹路径集合（为 `null` 时回退到排除集判定）。
     * @param excludedFolders 用户主动取消勾选的文件夹路径集合。
     * @return 命中勾选范围返回 `true`，否则返回 `false`。
     */
    fun matchesSelectedFolders(
        rawRelativePath: String?,
        selectedFolders: Set<String>?,
        excludedFolders: Set<String> = emptySet()
    ): Boolean {
        val normalized = normalizeRelativeFolderPath(rawRelativePath)
        if (selectedFolders != null) {
            val normalizedSelected = selectedFolders.mapTo(HashSet(selectedFolders.size)) {
                normalizeRelativeFolderPath(it)
            }
            return normalized in normalizedSelected
        }
        if (excludedFolders.isEmpty()) return true
        val normalizedExcluded = excludedFolders.mapTo(HashSet(excludedFolders.size)) {
            normalizeRelativeFolderPath(it)
        }
        return normalized !in normalizedExcluded
    }

    /**
     * 为目标文件生成不冲突的唯一路径，若已存在则追加 `_1`、`_2` 后缀并保留原扩展名。
     *
     * @param file 期望落盘的目标文件。
     * @return 当前磁盘上尚不存在的安全目标文件。
     */
    fun uniqueDestination(file: File): File {
        if (!file.exists()) return file
        val base = file.nameWithoutExtension
        val extension = file.extension.takeIf { it.isNotBlank() }?.let { ".$it" }.orEmpty()
        var suffix = 1
        var candidate: File
        do {
            candidate = File(file.parentFile, "${base}_$suffix$extension")
            suffix++
        } while (candidate.exists())
        return candidate
    }

    /**
     * 根据 MIME 类型区分录音目录中的音频本体与附属文件。
     *
     * @param mimeType 文件 MIME 类型字符串。
     * @return 以 `audio/` 开头时返回 [RecordingFileKind.AUDIO]，其余返回 [RecordingFileKind.ATTACHMENT]。
     */
    fun recordingFileKind(mimeType: String?): RecordingFileKind =
        if (mimeType?.startsWith("audio/", ignoreCase = true) == true) {
            RecordingFileKind.AUDIO
        } else {
            RecordingFileKind.ATTACHMENT
        }

    /**
     * 将单个内容提供方输入流复制到全新目标文件，支持流式字节进度回调。
     *
     * 来源未提供数据流时视为异常；发生 I/O 失败或取消时会清理残留的部分目标文件。
     *
     * @param sourceName 来源文件名（用于可读错误提示）。
     * @param target 目标落盘文件（必须尚不存在）。
     * @param shouldCancel 取消状态检测回调。
     * @param onBytesCopied 可选字节增量回调，每次写入一个缓冲区后传入本次写入的字节数。
     * @param openInput 延迟打开输入流的工厂函数。
     * @return 实际复制的字节数。
     * @throws IOException 当目标已存在、输入流为空或读写失败时抛出。
     * @throws CancellationException 当复制过程被取消时抛出。
     */
    fun copyToFile(
        sourceName: String,
        target: File,
        shouldCancel: () -> Boolean = { false },
        onBytesCopied: ((Long) -> Unit)? = null,
        openInput: () -> InputStream?
    ): Long {
        checkCancelled(shouldCancel)
        if (target.exists()) throw IOException("目标文件已存在：$sourceName")
        val input = openInput() ?: throw IOException("无法读取文件 $sourceName：来源未提供数据流")
        try {
            target.parentFile?.mkdirs()
            input.use { source ->
                FileOutputStream(target).use { output ->
                    return copyWithCancellation(source, output, shouldCancel, onBytesCopied)
                }
            }
        } catch (error: Throwable) {
            runCatching { target.delete() }
            throw error
        }
    }

    /**
     * 按固定块大小分片复制数据流，并在每次读取前及最终读取后检查取消状态，同时可选回报每次写入的字节增量。
     *
     * @param input 源输入流。
     * @param output 目标输出流。
     * @param shouldCancel 取消状态检测回调。
     * @param onBytesCopied 可选字节增量回调，每次写出有效字节块后触发。
     * @return 实际复制的字节数。
     * @throws CancellationException 当复制过程被取消时抛出。
     */
    fun copyWithCancellation(
        input: InputStream,
        output: OutputStream,
        shouldCancel: () -> Boolean = { false },
        onBytesCopied: ((Long) -> Unit)? = null
    ): Long {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var copied = 0L
        while (true) {
            checkCancelled(shouldCancel)
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            output.write(buffer, 0, count)
            copied += count
            onBytesCopied?.invoke(count.toLong())
        }
        checkCancelled(shouldCancel)
        return copied
    }

    /**
     * 检查取消状态并在已取消时抛出 [CancellationException]。
     *
     * @param shouldCancel 取消状态回调。
     */
    private fun checkCancelled(shouldCancel: () -> Boolean) {
        if (shouldCancel()) throw CancellationException("扩展数据复制已取消")
    }
}
