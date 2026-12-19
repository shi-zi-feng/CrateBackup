package io.cratebackup.app.data

import android.net.Uri
import android.provider.DocumentsContract
import java.io.File

/**
 * 将 SAF 外置存储目录树解析为 Root 进程可直接访问的真实文件系统路径。
 *
 * Android 文件选择器返回的是 `content://` URI，普通应用只能通过 `ContentResolver` 访问，
 * 但 Root Rust CLI 需要接收普通路径。该对象仅接受外置存储 DocumentsProvider 的文档 ID，
 * 将 `primary:` 与可移动卷 ID 映射到 `/storage` 下的挂载路径，并拒绝路径穿越片段。
 * 解析失败时调用方应继续保留 SAF 镜像模式。此类只做纯路径转换，不执行 I/O，也不改变 URI 授权生命周期。
 */
object RootStoragePathResolver {

    /**
     * 将目录树 URI 转换为 Root 可写的外置存储路径。
     *
     * @param treeUriString 通过 `OpenDocumentTree` 获得的目录树 URI。
     * @return 真实挂载路径，无法安全解析时返回 `null`。
     */
    fun resolve(treeUriString: String?): String? {
        if (treeUriString.isNullOrBlank()) return null
        val uri = runCatching { Uri.parse(treeUriString) }.getOrNull() ?: return null
        if (!DocumentsContract.isTreeUri(uri)) return null

        val documentId = runCatching { DocumentsContract.getTreeDocumentId(uri) }
            .getOrNull()
            ?.trim()
            ?: return null
        if (documentId.startsWith("raw:/storage/")) {
            val rawPath = File(documentId.removePrefix("raw:"))
            val normalizedRaw = runCatching { rawPath.canonicalPath }.getOrNull() ?: return null
            return normalizedRaw.takeIf { isRootManagedPath(it) }
        }
        val separator = documentId.indexOf(':')
        if (separator <= 0 || separator == documentId.lastIndex) return null

        val volumeId = documentId.substring(0, separator)
        val relativePath = documentId.substring(separator + 1)
        val segments = relativePath.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." || it.contains('\u0000') }) return null

        val root = when {
            volumeId.equals("primary", ignoreCase = true) ->
                File("/storage/emulated/0")
            volumeId.matches(Regex("[A-Za-z0-9_-]+")) ->
                File("/storage/$volumeId")
            else -> return null
        }
        val resolved = segments.fold(root) { parent, segment -> File(parent, segment) }
        val normalized = runCatching { resolved.canonicalPath }.getOrNull() ?: return null
        val rootPath = runCatching { root.canonicalPath }.getOrNull() ?: return null
        if (normalized != rootPath && !normalized.startsWith("$rootPath${File.separator}")) {
            return null
        }
        return normalized
    }

    /**
     * 判断路径是否属于 Root 直写外置存储范围。
     *
     * @param path 待判断的绝对路径。
     * @return 路径位于 `/storage` 或 `/mnt/media_rw` 下时返回 `true`。
     */
    fun isRootManagedPath(path: String): Boolean {
        val normalized = path.trim().replace('\\', '/')
        return normalized.startsWith("/storage/") || normalized.startsWith("/mnt/media_rw/")
    }
}
