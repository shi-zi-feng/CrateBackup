package io.cratebackup.app.domain

import java.io.File

/**
 * 三步式专项恢复向导第 2 步的恢复范围枚举。
 *
 * 允许用户在选定历史备份批次后，按业务维度快速锁定只恢复应用、只恢复相册照片与视频、
 * 只恢复其他扩展数据，或一次性全量恢复整个批次。
 *
 * @property title 面向用户的中文范围主标题。
 * @property subtitle 面向用户的范围说明文案。
 * @property badgeLabel 顶部导航栏与步骤提示中使用的紧凑徽章文案。
 */
enum class RestoreScope(
    val title: String,
    val subtitle: String,
    val badgeLabel: String
) {
    /**
     * 全部恢复：包含该批次中的应用、相册照片与视频以及其他扩展数据。
     */
    ALL(
        title = "全部恢复",
        subtitle = "一次性还原该批次中的所有应用、相册媒体与扩展数据",
        badgeLabel = "全部"
    ),

    /**
     * 仅恢复应用：仅筛选并勾选该批次中的应用程序本体及应用数据归档。
     */
    APPS_ONLY(
        title = "仅恢复应用",
        subtitle = "仅还原应用程序本体与私有/外部数据，跳过相册与系统扩展数据",
        badgeLabel = "仅应用"
    ),

    /**
     * 仅恢复相册照片与视频：快速单独恢复媒体归档，不触碰设备已安装应用。
     */
    MEDIA_ONLY(
        title = "仅恢复相册照片与视频",
        subtitle = "专注恢复该批次中的照片与视频归档，不影响已安装应用与设置",
        badgeLabel = "仅相册"
    ),

    /**
     * 仅恢复其他扩展数据，其中包含用户自行备份的文件与文件夹。
     */
    EXTENDED_ONLY(
        title = "仅恢复其他扩展数据",
        subtitle = "文件与文件夹、联系人、短信、通话记录、Wi-Fi 配置、桌面布局、笔记与录音",
        badgeLabel = "仅扩展"
    )
}

/**
 * 单个恢复范围在当前备份批次下的数量与体积统计快照。
 *
 * @property scope 对应的恢复范围枚举。
 * @property itemCount 该范围内可恢复的归档条目数。
 * @property totalBytes 该范围内所有归档的累计字节数。
 * @property available 当前批次是否包含至少一条属于该范围的归档。
 */
data class RestoreScopeStats(
    val scope: RestoreScope,
    val itemCount: Int,
    val totalBytes: Long,
    val available: Boolean
)

/**
 * 备份批次在三步式恢复向导第 2 步的分类汇总模型。
 *
 * 供「选择恢复范围」页面一次性展示四张视觉卡片的条目数、总大小与可用性状态，
 * 避免 UI 层在重组期间重复遍历归档列表。
 *
 * @property totalCount 批次全部归档总数。
 * @property totalBytes 批次全部归档总字节数。
 * @property appCount 应用归档总数（不含扩展数据与相册媒体）。
 * @property appBytes 应用归档总字节数。
 * @property mediaCount 相册照片与视频归档总数。
 * @property mediaBytes 相册照片与视频归档总字节数。
 * @property otherExtendedCount 除相册媒体外的其他扩展数据归档总数。
 * @property otherExtendedBytes 除相册媒体外的其他扩展数据归档总字节数。
 * @property extendedTypeCounts 各类其他扩展数据（不含 [ExtendedDataType.PHOTOS_VIDEOS]）的数量映射。
 */
data class RestoreScopeSummary(
    val totalCount: Int = 0,
    val totalBytes: Long = 0L,
    val appCount: Int = 0,
    val appBytes: Long = 0L,
    val mediaCount: Int = 0,
    val mediaBytes: Long = 0L,
    val otherExtendedCount: Int = 0,
    val otherExtendedBytes: Long = 0L,
    val extendedTypeCounts: Map<ExtendedDataType, Int> = emptyMap()
) {
    /**
     * 返回指定 [RestoreScope] 对应的数量、体积与可用性统计。
     *
     * @param scope 目标恢复范围。
     * @return 该范围的不可变统计对象。
     */
    fun statsFor(scope: RestoreScope): RestoreScopeStats = when (scope) {
        RestoreScope.ALL -> RestoreScopeStats(
            scope = scope,
            itemCount = totalCount,
            totalBytes = totalBytes,
            available = totalCount > 0
        )

        RestoreScope.APPS_ONLY -> RestoreScopeStats(
            scope = scope,
            itemCount = appCount,
            totalBytes = appBytes,
            available = appCount > 0
        )

        RestoreScope.MEDIA_ONLY -> RestoreScopeStats(
            scope = scope,
            itemCount = mediaCount,
            totalBytes = mediaBytes,
            available = mediaCount > 0
        )

        RestoreScope.EXTENDED_ONLY -> RestoreScopeStats(
            scope = scope,
            itemCount = otherExtendedCount,
            totalBytes = otherExtendedBytes,
            available = otherExtendedCount > 0
        )
    }

    /**
     * 返回当前批次中所有可用的恢复范围列表（按向导卡片展示顺序排列）。
     *
     * @return 可点击进入第 3 步的 [RestoreScope] 列表。
     */
    fun availableScopes(): List<RestoreScope> = RestoreScope.entries.filter { statsFor(it).available }
}

/**
 * 判断单条归档记录是否属于「相册照片与视频」媒体归档。
 *
 * 同时兼容汇总型 [ExtendedDataType.PHOTOS_VIDEOS] 以及拆分后的独立照片/视频类型名称，
 * 确保多分支集成后无需重复修改判断逻辑。
 *
 * @return 若为相册照片或视频类媒体归档返回 `true`。
 */
fun ArchiveRecord.isMediaArchive(): Boolean {
    if (!isExtendedData) return false
    val type = extendedDataType ?: return false
    return type == ExtendedDataType.PHOTOS_VIDEOS ||
        type.name == "PHOTOS" ||
        type.name == "VIDEOS"
}

/**
 * 判断单条归档记录是否属于「其他扩展数据」（除相册媒体外的联系人、短信、Wi-Fi、笔记、录音等）。
 *
 * @return 若为扩展数据且非相册媒体归档返回 `true`。
 */
fun ArchiveRecord.isOtherExtendedArchive(): Boolean =
    isExtendedData && !isMediaArchive()

/**
 * 判断单条归档记录是否命中指定的 [RestoreScope] 恢复范围。
 *
 * @param scope 目标恢复范围。
 * @return 命中返回 `true`。
 */
fun ArchiveRecord.matchesRestoreScope(scope: RestoreScope): Boolean = when (scope) {
    RestoreScope.ALL -> true
    RestoreScope.APPS_ONLY -> !isExtendedData
    RestoreScope.MEDIA_ONLY -> isMediaArchive()
    RestoreScope.EXTENDED_ONLY -> isOtherExtendedArchive()
}

/**
 * 按指定 [RestoreScope] 过滤归档列表，保持原始排序不变。
 *
 * @param scope 目标恢复范围。
 * @return 过滤后的归档记录列表。
 */
fun List<ArchiveRecord>.filterByRestoreScope(scope: RestoreScope): List<ArchiveRecord> =
    if (scope == RestoreScope.ALL) this else filter { it.matchesRestoreScope(scope) }

/**
 * 基于当前批次的全部归档记录构建 [RestoreScopeSummary] 分类汇总模型。
 *
 * 单次线性遍历完成所有计数与体积聚合，时间复杂度 O(N)。
 *
 * @return 包含四类恢复范围统计的汇总对象。
 */
fun List<ArchiveRecord>.buildRestoreScopeSummary(): RestoreScopeSummary {
    var totalBytes = 0L
    var appCount = 0
    var appBytes = 0L
    var mediaCount = 0
    var mediaBytes = 0L
    var otherExtCount = 0
    var otherExtBytes = 0L
    val extCounts = LinkedHashMap<ExtendedDataType, Int>()

    for (archive in this) {
        val size = archive.archiveSizeBytes.coerceAtLeast(0L)
        totalBytes += size
        when {
            !archive.isExtendedData -> {
                appCount++
                appBytes += size
            }

            archive.isMediaArchive() -> {
                mediaCount++
                mediaBytes += size
            }

            else -> {
                otherExtCount++
                otherExtBytes += size
                val type = archive.extendedDataType
                if (type != null) {
                    extCounts[type] = (extCounts[type] ?: 0) + 1
                }
            }
        }
    }

    return RestoreScopeSummary(
        totalCount = size,
        totalBytes = totalBytes,
        appCount = appCount,
        appBytes = appBytes,
        mediaCount = mediaCount,
        mediaBytes = mediaBytes,
        otherExtendedCount = otherExtCount,
        otherExtendedBytes = otherExtBytes,
        extendedTypeCounts = extCounts
    )
}

/**
 * 提取相册媒体或扩展数据归档的可读目录/来源分组标签，用于第 3 步明细页的文件夹快捷筛选。
 *
 * 优先级：用户自定义备注（若包含目录提示） -> 归档路径的直接父目录名（过滤通用占位目录名） -> 默认分组标签。
 *
 * @return 非空的分组/文件夹显示名称。
 */
fun ArchiveRecord.extractFolderGroupLabel(): String {
    val trimmedNote = note.trim()
    if (trimmedNote.isNotEmpty() && (trimmedNote.contains('/') || trimmedNote.contains('\\'))) {
        val segment = trimmedNote.replace('\\', '/').trimEnd('/').substringAfterLast('/').trim()
        if (segment.isNotEmpty()) {
            return segment
        }
    }
    if (archivePath.isNotBlank()) {
        val normalized = archivePath.replace('\\', '/')
        val parentName = File(normalized).parentFile?.name?.trim().orEmpty()
        if (parentName.isNotEmpty() &&
            !parentName.equals("archives", ignoreCase = true) &&
            !parentName.equals("CrateBackup", ignoreCase = true) &&
            !parentName.equals("files", ignoreCase = true)
        ) {
            return parentName
        }
    }
    return when (extendedDataType) {
        ExtendedDataType.PHOTOS_VIDEOS -> "默认相册"
        ExtendedDataType.NOTES -> "笔记目录"
        ExtendedDataType.RECORDINGS -> "录音目录"
        ExtendedDataType.FILES -> "文件与文件夹"
        else -> extendedDataType?.label ?: "默认目录"
    }
}
