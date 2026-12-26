package io.cratebackup.app.data

import android.content.Context
import android.net.Uri
import android.util.Log
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.MediaFolderBucket
import io.cratebackup.app.domain.MediaKind
import io.cratebackup.app.extended.ExtendedFileOperations
import org.json.JSONArray
import org.json.JSONException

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
     * 当持久化 JSON 已损坏时，会先将原始损坏字符串保留至备份键再抛出 [IllegalStateException]，
     * 严禁静默返回空集导致此前被排除的隐私文件夹重新纳入备份。
     *
     * @param context 应用上下文。
     * @param kind 相册媒体分类（[MediaKind.PHOTOS] 或 [MediaKind.VIDEOS]）。
     * @return 规范化后的已排除文件夹相对路径集合（键不存在时返回空集表示全选）。
     * @throws IllegalStateException 存储的排除集 JSON 已损坏时抛出。
     */
    fun excludedMediaFolders(context: Context, kind: MediaKind): Set<String> {
        val prefs = preferences(context)
        val key = excludedFoldersKey(kind)
        val raw = prefs.getString(key, null) ?: return emptySet()
        return try {
            parseExcludedFoldersJson(raw)
        } catch (error: IllegalStateException) {
            // 保留原始损坏键值与备份副本，避免后续读取或切换勾选静默覆盖用户的隐私排除配置。
            prefs.edit()
                .putString("${key}_corrupt_backup", raw)
                .apply()
            runCatching {
                Log.w(LOG_TAG, "相册排除文件夹配置损坏: kind=${kind.archiveSubDir}")
            }
            throw error
        }
    }

    /**
     * 持久化指定相册媒体分类被用户取消勾选的文件夹相对路径集合。
     *
     * 用户显式保存新集合时会一并清理此前因 JSON 损坏生成的备份键。
     *
     * @param context 应用上下文。
     * @param kind 相册媒体分类。
     * @param excludedFolders 待排除的文件夹相对路径集合。
     */
    fun setExcludedMediaFolders(context: Context, kind: MediaKind, excludedFolders: Set<String>) {
        val key = excludedFoldersKey(kind)
        val serialized = serializeExcludedFoldersJson(excludedFolders)
        preferences(context).edit()
            .putString(key, serialized)
            .remove("${key}_corrupt_backup")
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
     * 从 JSON 数组文本反序列化已排除文件夹集合。
     *
     * 遇到空白、非法 JSON 或非字符串数组项时直接抛出 [IllegalStateException]，
     * 绝不静默返回空集而把用户排除过的隐私文件夹重新纳入备份。
     *
     * @param rawJson JSON 数组字符串。
     * @return 规范化后的已排除文件夹相对路径集合。
     * @throws IllegalStateException JSON 格式损坏或包含非法元素类型时抛出。
     */
    internal fun parseExcludedFoldersJson(rawJson: String): Set<String> {
        if (rawJson.isBlank()) {
            throw IllegalStateException("已排除文件夹配置内容为空白，无法安全解析")
        }
        return try {
            val arr = JSONArray(rawJson)
            val result = LinkedHashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val rawItem = arr.opt(i)
                if (rawItem !is String) {
                    throw IllegalStateException("已排除文件夹配置包含非字符串项，索引=$i")
                }
                result.add(ExtendedFileOperations.normalizeRelativeFolderPath(rawItem))
            }
            result
        } catch (error: JSONException) {
            throw IllegalStateException("已排除文件夹配置 JSON 已损坏，拒绝静默回退为全选", error)
        }
    }

    private const val LOG_TAG = "CrateBackup.ExtSource"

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
