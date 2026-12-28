package io.cratebackup.app.data

import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import java.io.File

/**
 * 将 SAF 外置存储目录树解析为 Root 进程可直接访问的真实文件系统路径。
 *
 * Android 文件选择器返回的是 `content://` URI，普通应用只能通过 `ContentResolver` 访问，
 * 但 Root Rust CLI 需要接收普通路径。该对象仅解释系统外置存储文档 ID 及下载提供方的 raw 路径，
 * 将 `primary:` 与可移动卷 ID 映射到 `/storage` 下的挂载路径，并拒绝路径穿越片段。
 * 解析失败时调用方应继续保留 SAF 镜像模式。此类只做纯路径转换，不执行 I/O，也不改变 URI 授权生命周期。
 */
object RootStoragePathResolver {

    /** 仅将系统外置存储提供方的卷标解释为挂载名，避免其他提供方的数据库 ID 被当成目录。 */
    private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

    /** 下载提供方只有显式的 raw 绝对路径可以对应到共享卷。 */
    private const val DOWNLOADS = "com.android.providers.downloads.documents"

    /** 可移动卷标必须是单个安全路径段，不能借用模拟存储或系统别名。 */
    private val volumePattern = Regex("[A-Za-z0-9_-]+")

    /** 系统伪卷名不能当成独立挂载点，否则会绕开模拟存储用户号检查。 */
    private val reservedVolumes = setOf("emulated", "self", "primary", "raw", "home")

    /** 主存储别名仅用于翻译系统目录树，不直接传给 Root，也不扩展复制和删除的白名单。 */
    private val primaryAliases = listOf("/sdcard", "/mnt/sdcard", "/storage/self/primary", "/storage/emulated/legacy")

    /**
     * 在调用线程按当前 Android 用户解析系统目录树，不查询文件系统，也不跟随应用命名空间中的链接。
     * 先核对提供方和完整的树 ID，避免把子文档误解为上级目录。异常或歧义统一交回 SAF。
     *
     * @param treeUriString 通过 OpenDocumentTree 获得的目录树 URI。
     * @return 规范化的共享卷路径，无法确定所选目录时返回 null。
     */
    fun resolve(treeUriString: String?): String? {
        if (treeUriString.isNullOrBlank()) return null
        val uri = runCatching { Uri.parse(treeUriString) }.getOrNull() ?: return null
        if (uri.scheme != "content" || (uri.authority != EXTERNAL_STORAGE && uri.authority != DOWNLOADS)) return null
        if (!DocumentsContract.isTreeUri(uri)) return null
        val documentId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        val parts = uri.pathSegments
        if (parts.size != 2 && !(parts.size == 4 && parts[2] == "document" && parts[3] == documentId)) return null

        // su 的当前用户通常为 0，不能让它自行展开工作资料或分身空间的 /sdcard。
        val primary = "/storage/emulated/${Process.myUid() / 100_000}"
        if (documentId.startsWith("raw:")) {
            val raw = normalizePosixPath(documentId.removePrefix("raw:")) ?: return null
            val alias = primaryAliases.firstOrNull { raw == it || raw.startsWith("$it/") }
            val mapped = if (alias == null) raw else primary + raw.removePrefix(alias)
            if (!mapped.startsWith("/storage/")) return null
            val root = managedVolumeRoot(mapped) ?: return null
            return mapped.takeIf { !root.startsWith("/storage/emulated/") || root == primary }
        }
        if (uri.authority != EXTERNAL_STORAGE) return null

        val separator = documentId.indexOf(':')
        if (separator <= 0) return null
        val volume = documentId.substring(0, separator)
        val root = when {
            volume.equals("primary", ignoreCase = true) -> primary
            isRemovableVolume(volume) -> "/storage/$volume"
            else -> return null
        }
        return normalizePosixPath("$root/${documentId.substring(separator + 1)}")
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
     * 仅按字面校验 Root 读写、复制和删除的共享卷路径，不进行 I/O，不把相对路径修剪为绝对路径。
     *
     * @param path 待判断的原始路径。
     * @return 路径包含完整的模拟存储用户号或可移动卷标时返回 true，链接仍须由操作方逐级防护。
     */
    fun isRootManagedPath(path: String): Boolean = managedVolumeRoot(path) != null

    /**
     * 按完整路径段确定不可创建的挂载根，在调用线程执行纯词法检查。
     *
     * @param path 未经链接展开的绝对路径。
     * @return 已识别的卷根，缺少卷标、用户号非法或出现危险片段时返回 null。
     */
    internal fun managedVolumeRoot(path: String): String? {
        val normalized = normalizePosixPath(path) ?: return null
        if (normalized != path.trimEnd('/')) return null
        if (normalized.startsWith("/storage/emulated/")) {
            val user = normalized.removePrefix("/storage/emulated/").substringBefore('/')
            val id = user.toIntOrNull() ?: return null
            return "/storage/emulated/$user".takeIf { id >= 0 && id.toString() == user }
        }
        val prefix = when {
            normalized.startsWith("/storage/") -> "/storage/"
            normalized.startsWith("/mnt/media_rw/") -> "/mnt/media_rw/"
            else -> return null
        }
        val volume = normalized.removePrefix(prefix).substringBefore('/')
        return "$prefix$volume".takeIf { isRemovableVolume(volume) }
    }

    /**
     * 排除由系统解释的伪卷名，防止把别名或缺失的 raw 路径拼成可移动卷。
     *
     * @param volume 从文档 ID 或挂载路径取出的单个卷名。
     * @return 可作为独立卷标时返回 true，无 I/O。
     */
    private fun isRemovableVolume(volume: String): Boolean =
        volumePattern.matches(volume) && volume.lowercase() !in reservedVolumes

    /**
     * 仅合并 POSIX 分隔符，不允许先解析穿越段或修剪成另一个目录，避免检查与 Root 实际操作不一致。
     *
     * @param path 待校验的原始路径。
     * @return 规范化后的绝对路径，格式非法或含路径穿越时返回 null。
     */
    private fun normalizePosixPath(path: String): String? {
        if (!path.startsWith('/') || '\\' in path || path.any { it.isISOControl() || it == '\uFFFD' }) return null
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." || it.endsWith(' ') }) return null
        return "/${segments.joinToString("/")}"
    }
}
