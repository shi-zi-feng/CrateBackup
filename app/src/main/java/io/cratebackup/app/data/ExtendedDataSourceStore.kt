package io.cratebackup.app.data

import android.content.Context
import android.net.Uri
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.MediaFolderBucket
import io.cratebackup.app.domain.MediaKind
import io.cratebackup.app.extended.ExtendedFileOperations
import org.json.JSONArray

/**
 * 存储用户通过 SAF 选择的笔记/录音来源文件夹配置，以及相册照片/视频的文件夹勾选过滤配置。
 *
 * 相册文件夹过滤采用「默认全选、持久化排除集」策略：
 * - 用户未手动取消任何文件夹时，自动包含全部新发现与已有相册文件夹；
 * - 用户在相册照片或相册视频卡片下拉列表中取消勾选某些文件夹后，仅持久化被取消的相对路径集合，
 *   以确保后续备份严格排除这些文件夹，同时新出现的相册文件夹仍可自动纳入。
 */
object ExtendedDataSourceStore {
    private const val PREFERENCES_NAME = "extended_data_sources"

    /**
     * 读取指定扩展数据类型（笔记或录音）已保存的 SAF 目录树 URI。
     *
     * @param context 应用上下文。
     * @param type 扩展数据类型（[ExtendedDataType.NOTES] 或 [ExtendedDataType.RECORDINGS]）。
     * @return 已持久化的目录树 [Uri]，未设置时返回 `null`。
     */
    fun treeUri(context: Context, type: ExtendedDataType): Uri? =
        preferences(context).getString(uriKey(type), null)?.let { Uri.parse(it) }

    /**
     * 读取指定扩展数据类型已保存的来源文件夹显示名。
     *
     * @param context 应用上下文。
     * @param type 扩展数据类型。
     * @return 文件夹显示名称，未设置时返回 `null`。
     */
    fun displayName(context: Context, type: ExtendedDataType): String? =
        preferences(context).getString(nameKey(type), null)

    /**
     * 持久化用户通过 SAF 选择的笔记或录音来源文件夹 URI 与展示名称。
     *
     * @param context 应用上下文。
     * @param type 扩展数据类型。
     * @param uri 已获取持久读取权限的目录树 URI。
     * @param displayName 文件夹可读名称。
     */
    fun save(context: Context, type: ExtendedDataType, uri: Uri, displayName: String) {
        preferences(context).edit()
            .putString(uriKey(type), uri.toString())
            .putString(nameKey(type), displayName)
            .apply()
    }

    /**
     * 读取用户为指定相册媒体分类（照片或视频）主动取消勾选的文件夹相对路径集合。
     *
     * @param context 应用上下文。
     * @param kind 相册媒体分类（[MediaKind.PHOTOS] 或 [MediaKind.VIDEOS]）。
     * @return 规范化后的已排除文件夹相对路径集合（默认空集表示全选）。
     */
    fun excludedMediaFolders(context: Context, kind: MediaKind): Set<String> {
        val raw = preferences(context).getString(excludedFoldersKey(kind), null) ?: return emptySet()
        return parseExcludedFoldersJson(raw)
    }

    /**
     * 持久化指定相册媒体分类被用户取消勾选的文件夹相对路径集合。
     *
     * @param context 应用上下文。
     * @param kind 相册媒体分类。
     * @param excludedFolders 待排除的文件夹相对路径集合。
     */
    fun setExcludedMediaFolders(context: Context, kind: MediaKind, excludedFolders: Set<String>) {
        val serialized = serializeExcludedFoldersJson(excludedFolders)
        preferences(context).edit()
            .putString(excludedFoldersKey(kind), serialized)
            .apply()
    }

    /**
     * 切换单个相册文件夹的勾选状态并立即持久化，返回更新后的排除集合。
     *
     * @param context 应用上下文。
     * @param kind 相册媒体分类。
     * @param folderRelativePath 目标文件夹相对路径。
     * @return 更新后的已排除文件夹相对路径集合。
     */
    fun toggleMediaFolderSelection(
        context: Context,
        kind: MediaKind,
        folderRelativePath: String
    ): Set<String> {
        val normalized = ExtendedFileOperations.normalizeRelativeFolderPath(folderRelativePath)
        val updated = excludedMediaFolders(context, kind).toMutableSet()
        if (normalized in updated) {
            updated.remove(normalized)
        } else {
            updated.add(normalized)
        }
        setExcludedMediaFolders(context, kind, updated)
        return updated
    }

    /**
     * 根据扫描到的全部文件夹分桶与当前排除集，计算实际生效的已勾选文件夹相对路径集合。
     *
     * @param buckets 扫描到的全部文件夹分桶列表。
     * @param excludedFolders 当前已排除的文件夹相对路径集合。
     * @return 实际参与备份与大小汇总的已勾选文件夹相对路径集合。
     */
    fun effectiveSelectedFolders(
        buckets: List<MediaFolderBucket>,
        excludedFolders: Set<String>
    ): Set<String> {
        val normalizedExcluded = excludedFolders.mapTo(HashSet(excludedFolders.size)) {
            ExtendedFileOperations.normalizeRelativeFolderPath(it)
        }
        return buckets
            .map { ExtendedFileOperations.normalizeRelativeFolderPath(it.relativePath) }
            .filterNot { it in normalizedExcluded }
            .toCollection(LinkedHashSet())
    }

    /**
     * 将已排除文件夹集合序列化为排序稳定的 JSON 数组文本（供持久化与 JVM 单元测试复用）。
     *
     * @param excludedFolders 待排除文件夹相对路径集合。
     * @return JSON 数组字符串。
     */
    internal fun serializeExcludedFoldersJson(excludedFolders: Set<String>): String {
        val sorted = excludedFolders
            .map { ExtendedFileOperations.normalizeRelativeFolderPath(it) }
            .distinct()
            .sorted()
        return JSONArray(sorted).toString()
    }

    /**
     * 从 JSON 数组文本反序列化已排除文件夹集合，遇到损坏数据时安全降级为空集。
     *
     * @param rawJson JSON 数组字符串。
     * @return 规范化后的已排除文件夹相对路径集合。
     */
    internal fun parseExcludedFoldersJson(rawJson: String): Set<String> {
        return runCatching {
            val arr = JSONArray(rawJson)
            val result = LinkedHashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "")
                result.add(ExtendedFileOperations.normalizeRelativeFolderPath(item))
            }
            result
        }.getOrDefault(emptySet())
    }

    /**
     * 获取私有 SharedPreferences 实例。
     *
     * @param context 应用上下文。
     * @return 偏好存储对象。
     */
    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    /**
     * 生成 SAF 目录树 URI 存储键。
     *
     * @param type 扩展数据类型。
     * @return 键名。
     */
    private fun uriKey(type: ExtendedDataType) = "${type.name.lowercase()}_tree_uri"

    /**
     * 生成 SAF 目录树显示名存储键。
     *
     * @param type 扩展数据类型。
     * @return 键名。
     */
    private fun nameKey(type: ExtendedDataType) = "${type.name.lowercase()}_tree_name"

    /**
     * 生成相册排除文件夹列表存储键。
     *
     * @param kind 相册媒体分类。
     * @return 键名。
     */
    private fun excludedFoldersKey(kind: MediaKind) = "media_${kind.archiveSubDir}_excluded_folders_json"
}
