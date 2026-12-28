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
        if (separator <= 0) return null

        val volumeId = documentId.substring(0, separator)
        val relativePath = if (separator == documentId.lastIndex) "" else documentId.substring(separator + 1)
        val segments = relativePath.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." || it.contains('\u0000') || '\\' in it }) return null

        val root = when {
            volumeId.equals("primary", ignoreCase = true) -> "/storage/emulated/0"
            volumeId.matches(Regex("[A-Za-z0-9_-]+")) -> "/storage/$volumeId"
            else -> return null
        }
        val combined = if (segments.isEmpty()) root else "$root/${segments.joinToString("/")}"
        return normalizePosixPath(combined)?.takeIf { it == root || it.startsWith("$root/") }
    }

    /**
     * 仅将旧版 Root CLI 返回的主存储 CDC 快照位置映射回公开挂载路径，无文件读写。
     *
     * @param path 索引保存的原路径。
     * @param cdc 是否为去重快照。
     * @return 规范且符合仓库结构的路径映射结果，其余保留原值。
     */
    internal fun catalogPath(path: String, cdc: Boolean): String {
        if (!cdc || !path.startsWith("/data/media/") || !path.endsWith(".json")) return path
        val mapped = "/storage/emulated/" + path.removePrefix("/data/media/")
        return mapped.takeIf {
            isRootManagedPath(it) && File(it).parentFile?.parentFile?.name == "cdc_vault" &&
                File(it).parentFile?.name == "snapshots"
        } ?: path
    }

    /**
     * 判断路径是否属于合法且不含路径穿越的 Root 直写外置存储范围。
     *
     * 采用纯 POSIX 词法校验，严格拒绝空字节、反斜杠及 `.` / `..` 路径段，避免特权拷贝或删除脚本被越界路径劫持，
     * 同时确保不依赖宿主操作系统盘符语义。
     *
     * @param path 待判断的绝对路径。
     * @return 路径规范且位于 `/storage/` 或 `/mnt/media_rw/` 之下时返回 `true`。
     */
    fun isRootManagedPath(path: String): Boolean {
        val raw = path.trim()
        val normalized = normalizePosixPath(raw) ?: return false
        return (normalized.startsWith("/storage/") && normalized.length > "/storage/".length) ||
            (normalized.startsWith("/mnt/media_rw/") && normalized.length > "/mnt/media_rw/".length)
    }

    /**
     * 对 POSIX 绝对路径执行纯词法规范化，拒绝空字节、反斜杠以及 `.` / `..` 越界段。
     *
     * @param path 待校验的原始路径。
     * @return 规范化后的绝对路径；格式非法或含路径穿越时返回 `null`。
     */
    private fun normalizePosixPath(path: String): String? {
        if (path.isEmpty() || !path.startsWith("/") || path.contains('\u0000') || '\\' in path) {
            return null
        }
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." }) return null
        return if (segments.isEmpty()) "/" else "/${segments.joinToString("/")}"
    }
}
