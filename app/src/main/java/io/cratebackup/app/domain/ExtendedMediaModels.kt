package io.cratebackup.app.domain

import org.json.JSONArray
import org.json.JSONObject

/**
 * 相册媒体分类枚举，用于将「相册照片」与「相册视频」拆分为独立扫描、勾选、备份与恢复通道。
 *
 * @property label 面向用户的中文媒体分类名称。
 * @property archiveSubDir 归档内部 `extended/gallery/` 下的对应子目录名。
 */
enum class MediaKind(
    val label: String,
    val archiveSubDir: String
) {
    /**
     * 相册照片分类，对应归档内 `extended/gallery/photos/`。
     */
    PHOTOS("相册照片", "photos"),

    /**
     * 相册视频分类，对应归档内 `extended/gallery/videos/`。
     */
    VIDEOS("相册视频", "videos");

    /**
     * 映射到对应的 [ExtendedDataType] 扩展数据类型。
     *
     * @return 照片返回 [ExtendedDataType.PHOTOS]，视频返回 [ExtendedDataType.VIDEOS]。
     */
    fun toExtendedDataType(): ExtendedDataType = when (this) {
        PHOTOS -> ExtendedDataType.PHOTOS
        VIDEOS -> ExtendedDataType.VIDEOS
    }

    companion object {
        /**
         * 从 [ExtendedDataType] 解析对应的媒体分类。
         *
         * @param type 扩展数据类型。
         * @return 若为照片或视频返回对应 [MediaKind]，否则返回 `null`。
         */
        fun fromExtendedDataType(type: ExtendedDataType): MediaKind? = when (type) {
            ExtendedDataType.PHOTOS -> PHOTOS
            ExtendedDataType.VIDEOS -> VIDEOS
            else -> null
        }

        /**
         * 按名称或子目录名安全解析 [MediaKind]。
         *
         * @param raw 序列化名称或归档子目录名。
         * @return 匹配成功返回对应 [MediaKind]，否则返回 `null`。
         */
        fun fromSerializedNameOrNull(raw: String?): MediaKind? {
            val normalized = raw?.trim().orEmpty()
            if (normalized.isEmpty()) return null
            return entries.firstOrNull {
                it.name.equals(normalized, ignoreCase = true) ||
                    it.archiveSubDir.equals(normalized, ignoreCase = true)
            }
        }
    }
}

/**
 * 相册文件夹扫描所采用的底层统计引擎枚举。
 *
 * 用于记录双引擎自动择优与权限不足降档后的真实数据来源，便于界面展示与性能基准对比。
 *
 * @property label 面向用户的中文引擎标签。
 * @property code 结构化日志与基准报告使用的稳定引擎编码。
 */
enum class MediaScanEngine(
    val label: String,
    val code: String
) {
    /**
     * Rust 原生高速目录统计通道（复用 `libcratebackup_core.so` 多线程文件系统统计能力）。
     */
    RUST_NATIVE("Rust 原生加速", "rust_native"),

    /**
     * Android 系统 MediaStore 媒体库分组查询通道（标准权限即可运行，无需全盘直读）。
     */
    MEDIA_STORE("MediaStore 媒体库", "media_store"),

    /**
     * 当 Rust 原生直读条件或权限不满足时，自动降档至 MediaStore 媒体库通道。
     */
    AUTO_FALLBACK_MEDIA_STORE("MediaStore（自动降档）", "media_store_fallback")
}

/**
 * 单个相册媒体文件夹的聚合统计分桶模型。
 *
 * 同一物理目录（如 `DCIM/Camera`）若同时包含照片与视频，将在 [MediaKind.PHOTOS] 与
 * [MediaKind.VIDEOS] 下各自生成独立分桶，互不混淆文件数与体积。
 *
 * @property bucketId 分桶唯一标识（通常为规范化后的相对路径，例如 `"DCIM/Camera"`）。
 * @property displayName 面向用户的文件夹显示名（例如 `"Camera"`、`"Screenshots"`、`"WeChat"`）。
 * @property relativePath 规范化的外部存储相对路径（不含首尾斜杠，根目录为空串 `""`）。
 * @property kind 所属媒体分类（照片或视频）。
 * @property fileCount 该文件夹下匹配当前媒体分类的文件数量。
 * @property totalSizeBytes 该文件夹下匹配当前媒体分类的文件总字节数。
 * @property absoluteDirPath 可选的绝对目录路径（直读/Rust 通道可用时填充）。
 */
data class MediaFolderBucket(
    val bucketId: String,
    val displayName: String,
    val relativePath: String,
    val kind: MediaKind,
    val fileCount: Int,
    val totalSizeBytes: Long,
    val absoluteDirPath: String = ""
)

/**
 * 单次相册媒体文件夹扫描的完整结果与性能诊断指标。
 *
 * @property kind 本次扫描的媒体分类（照片或视频）。
 * @property folders 按总字节数降序排列的文件夹分桶列表。
 * @property totalFileCount 所有扫描到的文件夹文件总数。
 * @property totalSizeBytes 所有扫描到的文件夹总字节数。
 * @property engineUsed 本次最终采用的统计引擎。
 * @property elapsedMs 本次扫描总耗时（毫秒）。
 * @property fallbackReason 若发生自动降档或因权限受限回退，记录可读降档原因；否则为 `null`。
 * @property rustElapsedMs 若执行过 Rust 通道计时，记录其耗时（毫秒）；否则为 `null`。
 * @property mediaStoreElapsedMs 若执行过 MediaStore 通道计时，记录其耗时（毫秒）；否则为 `null`。
 */
data class MediaFolderScanResult(
    val kind: MediaKind,
    val folders: List<MediaFolderBucket>,
    val totalFileCount: Int,
    val totalSizeBytes: Long,
    val engineUsed: MediaScanEngine,
    val elapsedMs: Long,
    val fallbackReason: String? = null,
    val rustElapsedMs: Long? = null,
    val mediaStoreElapsedMs: Long? = null
)

/**
 * 单项扩展数据的异步预计大小与条目数统计结果。
 *
 * @property type 对应的扩展数据类型。
 * @property itemCount 预计条目数（联系人个数、短信条数、文件数量等）。
 * @property estimatedSizeBytes 预计占用的总字节数。
 * @property available 当前设备环境（权限/Root/来源目录）下是否可直接统计。
 * @property permissionRequired 是否因缺少运行时权限而尚未完成统计。
 * @property summaryText 面向卡片副标题展示的简短状态摘要（例如 `"需授予通讯录权限"`、`"未选择来源文件夹"`）。
 * @property mediaFolders 若为 [ExtendedDataType.PHOTOS] 或 [ExtendedDataType.VIDEOS]，包含扫描到的文件夹分桶列表。
 * @property scanEngine 若为相册媒体类型，记录实际采用的扫描引擎。
 * @property scanElapsedMs 本项统计耗时（毫秒）。
 * @property fallbackReason 若相册扫描发生自动降档，记录降档原因。
 * @property errorMessage 统计过程发生非致命异常时的简短错误说明。
 */
data class ExtendedDataEstimate(
    val type: ExtendedDataType,
    val itemCount: Int = 0,
    val estimatedSizeBytes: Long = 0L,
    val available: Boolean = true,
    val permissionRequired: Boolean = false,
    val summaryText: String = "",
    val mediaFolders: List<MediaFolderBucket> = emptyList(),
    val scanEngine: MediaScanEngine? = null,
    val scanElapsedMs: Long = 0L,
    val fallbackReason: String? = null,
    val errorMessage: String? = null
)

/**
 * 归档文件 `gallery_manifest.json` 中的单个媒体文件夹结构记录。
 *
 * 用于在后续恢复阶段向用户展示归档内包含哪些相册文件夹，并支持按文件夹细选恢复。
 *
 * @property relativePath 规范化的文件夹相对路径（如 `"DCIM/Camera"`）。
 * @property displayName 文件夹展示名称（如 `"Camera"`）。
 * @property kind 所属媒体分类（照片或视频）。
 * @property fileCount 该文件夹实际写入归档的文件数量。
 * @property totalSizeBytes 该文件夹实际写入归档的文件总字节数。
 */
data class GalleryManifestFolderEntry(
    val relativePath: String,
    val displayName: String,
    val kind: MediaKind,
    val fileCount: Int,
    val totalSizeBytes: Long
)

/**
 * 相册归档清单模型，对应归档内部 `extended/gallery/gallery_manifest.json`。
 *
 * 兼容旧版 v1 清单（仅包含 `imageCount`、`videoCount`、`authorizedImages`、`authorizedVideos`、
 * `exportedAtEpochMs`），并在 v2 中补充了已勾选文件夹列表与分文件夹文件数/体积明细。
 *
 * @property schemaVersion 清单结构版本号（当前为 `2`）。
 * @property imageCount 归档内照片总数。
 * @property videoCount 归档内视频总数。
 * @property imageTotalBytes 归档内照片总字节数。
 * @property videoTotalBytes 归档内视频总字节数。
 * @property authorizedImages 备份时是否具备照片读取授权。
 * @property authorizedVideos 备份时是否具备视频读取授权。
 * @property selectedPhotoFolders 备份时用户勾选的照片文件夹相对路径列表。
 * @property selectedVideoFolders 备份时用户勾选的视频文件夹相对路径列表。
 * @property folders 归档内各文件夹的结构化统计明细列表。
 * @property exportedAtEpochMs 清单生成时间戳（毫秒）。
 */
data class GalleryManifest(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val imageCount: Int = 0,
    val videoCount: Int = 0,
    val imageTotalBytes: Long = 0L,
    val videoTotalBytes: Long = 0L,
    val authorizedImages: Boolean = false,
    val authorizedVideos: Boolean = false,
    val selectedPhotoFolders: List<String> = emptyList(),
    val selectedVideoFolders: List<String> = emptyList(),
    val folders: List<GalleryManifestFolderEntry> = emptyList(),
    val exportedAtEpochMs: Long = System.currentTimeMillis()
) {
    /**
     * 将当前相册清单序列化为格式化 UTF-8 JSON 字符串。
     *
     * @return 标准 JSON 文本，可直接显式按 `Charsets.UTF_8` 落盘。
     */
    fun toJsonString(): String {
        val root = JSONObject()
        root.put("schemaVersion", schemaVersion)
        root.put("imageCount", imageCount)
        root.put("videoCount", videoCount)
        root.put("imageTotalBytes", imageTotalBytes)
        root.put("videoTotalBytes", videoTotalBytes)
        root.put("authorizedImages", authorizedImages)
        root.put("authorizedVideos", authorizedVideos)
        root.put("selectedPhotoFolders", JSONArray(selectedPhotoFolders))
        root.put("selectedVideoFolders", JSONArray(selectedVideoFolders))
        val foldersArr = JSONArray()
        for (entry in folders) {
            foldersArr.put(
                JSONObject()
                    .put("relativePath", entry.relativePath)
                    .put("displayName", entry.displayName)
                    .put("kind", entry.kind.name)
                    .put("fileCount", entry.fileCount)
                    .put("totalSizeBytes", entry.totalSizeBytes)
            )
        }
        root.put("folders", foldersArr)
        root.put("exportedAtEpochMs", exportedAtEpochMs)
        return root.toString(2)
    }

    /**
     * 将另一个媒体分类的清单统计合并进当前清单。
     *
     * 当同一批次先后执行 [ExtendedDataType.PHOTOS] 与 [ExtendedDataType.VIDEOS] 备份时，
     * 通过该方法保留双方的文件夹明细与授权状态，避免后者覆盖前者。
     *
     * @param kind 本次增量写入的媒体分类。
     * @param incoming 新增或更新的同分类清单数据。
     * @return 合并后的完整 [GalleryManifest]。
     */
    fun mergeKind(kind: MediaKind, incoming: GalleryManifest): GalleryManifest {
        val preservedFolders = folders.filterNot { it.kind == kind }
        val updatedFolders = preservedFolders + incoming.folders.filter { it.kind == kind }
        return when (kind) {
            MediaKind.PHOTOS -> copy(
                schemaVersion = CURRENT_SCHEMA_VERSION,
                imageCount = incoming.imageCount,
                imageTotalBytes = incoming.imageTotalBytes,
                authorizedImages = incoming.authorizedImages,
                selectedPhotoFolders = incoming.selectedPhotoFolders,
                folders = updatedFolders,
                exportedAtEpochMs = incoming.exportedAtEpochMs
            )

            MediaKind.VIDEOS -> copy(
                schemaVersion = CURRENT_SCHEMA_VERSION,
                videoCount = incoming.videoCount,
                videoTotalBytes = incoming.videoTotalBytes,
                authorizedVideos = incoming.authorizedVideos,
                selectedVideoFolders = incoming.selectedVideoFolders,
                folders = updatedFolders,
                exportedAtEpochMs = incoming.exportedAtEpochMs
            )
        }
    }

    companion object {
        /**
         * 当前相册清单结构版本号（v2 支持文件夹明细与按文件夹细选恢复）。
         */
        const val CURRENT_SCHEMA_VERSION: Int = 2

        /**
         * 从 UTF-8 JSON 字符串反序列化 [GalleryManifest]，兼容 v1 历史清单格式。
         *
         * @param rawJson 清单 JSON 字符串。
         * @return 解析后的 [GalleryManifest] 对象；若 JSON 格式非法将抛出异常由调用方决定降级。
         */
        fun fromJsonString(rawJson: String): GalleryManifest {
            val root = JSONObject(rawJson)
            val selectedPhotos = parseStringArray(root.optJSONArray("selectedPhotoFolders"))
            val selectedVideos = parseStringArray(root.optJSONArray("selectedVideoFolders"))
            val foldersArr = root.optJSONArray("folders")
            val parsedFolders = ArrayList<GalleryManifestFolderEntry>()
            if (foldersArr != null) {
                for (i in 0 until foldersArr.length()) {
                    val obj = foldersArr.optJSONObject(i) ?: continue
                    val kind = MediaKind.fromSerializedNameOrNull(obj.optString("kind", ""))
                        ?: continue
                    parsedFolders.add(
                        GalleryManifestFolderEntry(
                            relativePath = obj.optString("relativePath", ""),
                            displayName = obj.optString("displayName", ""),
                            kind = kind,
                            fileCount = obj.optInt("fileCount", 0).coerceAtLeast(0),
                            totalSizeBytes = obj.optLong("totalSizeBytes", 0L).coerceAtLeast(0L)
                        )
                    )
                }
            }
            return GalleryManifest(
                schemaVersion = root.optInt("schemaVersion", 1),
                imageCount = root.optInt("imageCount", 0).coerceAtLeast(0),
                videoCount = root.optInt("videoCount", 0).coerceAtLeast(0),
                imageTotalBytes = root.optLong("imageTotalBytes", 0L).coerceAtLeast(0L),
                videoTotalBytes = root.optLong("videoTotalBytes", 0L).coerceAtLeast(0L),
                authorizedImages = root.optBoolean("authorizedImages", false),
                authorizedVideos = root.optBoolean("authorizedVideos", false),
                selectedPhotoFolders = selectedPhotos,
                selectedVideoFolders = selectedVideos,
                folders = parsedFolders,
                exportedAtEpochMs = root.optLong("exportedAtEpochMs", 0L)
            )
        }

        /**
         * 安全解析 JSON 字符串数组为不可变字符串列表。
         *
         * @param array 可空 [JSONArray]。
         * @return 过滤空白项后的字符串列表。
         */
        private fun parseStringArray(array: JSONArray?): List<String> {
            if (array == null) return emptyList()
            val result = ArrayList<String>(array.length())
            for (i in 0 until array.length()) {
                val item = array.optString(i, "")
                result.add(item)
            }
            return result
        }
    }
}
