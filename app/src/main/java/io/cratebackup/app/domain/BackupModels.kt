package io.cratebackup.app.domain

import android.graphics.Bitmap

/**
 * 应用界面视觉主题风格。
 *
 * 支持在引导页第一步与设置页实时切换，并通过 DataStore Preferences 持久化。
 *
 * @property label 面向用户的中文主题名称。
 */
enum class AppThemeStyle(val label: String) {
    /**
     * 暖色牛皮纸与卡通纸箱工坊风格（粗墨线描边 + 偏移投影）。
     */
    CARTOON_CRAFT("卡通纸箱工坊"),

    /**
     * 纯正 Material Design 3 风格（Android 12+ 莫奈动态取色，自动跟随系统浅色/深色模式）。
     */
    MATERIAL_YOU("Material Design 3")
}

/**
 * 备份运行模式。
 *
 * 决定 CrateBackup 在扫描、打包与还原应用时使用 Root 特权、Shizuku 增强权限还是标准无 Root 权限。
 */
enum class BackupMode {
    /**
     * Root 全量模式：备份与还原 APK、Split APK、CE/DE 私有数据、多用户分身应用、系统应用及外部数据，并保留登录态元信息。
     */
    ROOT,

    /**
     * Shizuku 免 Root 增强模式：无需解锁 Root 即可静默安装 Split APK 并备份外部 `Android/data` 与 `Android/obb` 目录。
     */
    SHIZUKU,

    /**
     * 无 Root 轻享模式：备份与还原 APK、Split APK 以及可读的外部存储数据，还原时调起系统安装器。
     */
    NON_ROOT
}

/**
 * 云端 / NAS 远程备份协议类型枚举。
 *
 * @property label 面向用户的协议名称。
 * @property defaultPort 协议默认端口。
 * @property protocolKey 透传给 Rust 原生引擎的协议标识符。
 */
enum class CloudProtocol(
    val label: String,
    val defaultPort: Int,
    val protocolKey: String
) {
    /**
     * WebDAV（支持坚果云、Nextcloud、群晖/威联通 NAS 等）。
     */
    WEBDAV("WebDAV", 443, "webdav"),

    /**
     * SFTP（SSH 文件传输协议）。
     */
    SFTP("SFTP", 22, "sftp"),

    /**
     * SMB / NAS（局域网或内网共享存储协议）。
     */
    SMB("SMB (NAS)", 445, "smb")
}

/**
 * 云端 / NAS 远程存储配置（由 DataStore 持久化，密码绝不写入日志）。
 *
 * @property protocol 远程传输协议类型。
 * @property host 服务器域名或 IP。
 * @property port 服务端口。
 * @property username 登录用户名。
 * @property password 登录密码（Base64 UTF-8 存储，严禁日志输出）。
 * @property remotePath 远程目录路径（或 SMB 共享路径）。
 * @property useTls 是否启用 TLS/HTTPS（主要应用于 WebDAV）。
 */
data class CloudRemoteConfig(
    val protocol: CloudProtocol = CloudProtocol.WEBDAV,
    val host: String = "",
    val port: Int = 443,
    val username: String = "",
    val password: String = "",
    val remotePath: String = "/CrateBackup",
    val useTls: Boolean = true
)

/**
 * 定时自动增量备份策略配置（由 WorkManager 调度执行）。
 *
 * @property enabled 是否开启定时自动增量备份。
 * @property requireCharging 是否仅在充电时执行。
 * @property requireWifi 是否仅在 Wi-Fi（非计量网络）环境下执行。
 * @property nightOnly 是否仅在夜间（00:00–06:00）静默执行。
 * @property maxRetainedSnapshots 自动保留最近未锁定备份的份数（超出后自动清理旧未锁定归档，已锁定归档永不删除）。
 * @property scheduledHour 定时执行小时（24 小时制 `0..23`，默认 `2`，兼容原夜间窗口）。
 * @property scheduledMinute 定时执行分钟（`0..59`，默认 `0`）。
 */
data class ScheduleBackupConfig(
    val enabled: Boolean = false,
    val requireCharging: Boolean = true,
    val requireWifi: Boolean = true,
    val nightOnly: Boolean = true,
    val maxRetainedSnapshots: Int = 5,
    val scheduledHour: Int = DEFAULT_SCHEDULED_HOUR,
    val scheduledMinute: Int = DEFAULT_SCHEDULED_MINUTE
) {
    /**
     * 将当前配置的定时执行时间格式化为 24 小时制 `HH:mm` 字符串。
     *
     * 对越界数值自动钳制到 `0..23` 与 `0..59`，防止异常持久化数据导致界面展示错误。
     *
     * @return 补零后的 24 小时制时间文本（例如 `"02:00"`）。
     */
    fun formattedTime(): String {
        val safeHour = scheduledHour.coerceIn(0, 23)
        val safeMinute = scheduledMinute.coerceIn(0, 59)
        return "%02d:%02d".format(java.util.Locale.US, safeHour, safeMinute)
    }

    companion object {
        /**
         * 默认定时执行小时（凌晨 2 点，位于原 `00:00..06:00` 夜间静默窗口内）。
         */
        const val DEFAULT_SCHEDULED_HOUR = 2

        /**
         * 默认定时执行分钟（整点 0 分）。
         */
        const val DEFAULT_SCHEDULED_MINUTE = 0
    }
}

/**
 * 后台保活前台服务配置。
 *
 * @property enabled 是否开启后台保活常驻通知以防止大文件备份与定时任务被系统冻结。
 */
data class KeepAliveConfig(
    val enabled: Boolean = false
)

/**
 * 扩展个人与系统数据备份类型枚举。
 *
 * @property label 面向用户的中文数据类型名称。
 * @property requiresRoot 是否需要 Root 权限才能访问。
 */
enum class ExtendedDataType(
    val label: String,
    val requiresRoot: Boolean
) {
    /**
     * 设备联系人（通过系统 ContactsContract 备份与恢复）。
     */
    CONTACTS("联系人", false),

    /**
     * 短信记录（通过 Telephony.Sms 导出为 UTF-8 JSON）。
     */
    SMS("短信", false),

    /**
     * 通话记录（通过 CallLog 备份与恢复）。
     */
    CALL_LOGS("通话记录", false),

    /**
     * 已保存 Wi-Fi 配置（需 Root 读取系统 WifiConfigStore.xml）。
     */
    WIFI_CONFIG("Wi-Fi 配置", true),

    /**
     * 系统桌面图标与布局配置（需 Root 备份默认启动器数据库与配置）。
     */
    LAUNCHER_LAYOUT("桌面布局", true),

    /** 用户选择文件夹中的笔记导出文件与附件。 */
    NOTES("笔记", false),

    /** 用户选择文件夹中的录音文件，兼容不同厂商的目录结构。 */
    RECORDINGS("录音", false),

    /** 用户通过系统目录授权选取的普通文件与文件夹。 */
    FILES("文件与文件夹", false),

    /** 系统相册中的照片文件（支持按文件夹细选备份与恢复）。 */
    PHOTOS("相册照片", false),

    /** 系统相册中的视频文件（支持按文件夹细选备份与恢复）。 */
    VIDEOS("相册视频", false),

    /**
     * 历史归档兼容项：旧版合并的相册照片与视频类型。
     *
     * 新建备份流程应使用 [PHOTOS] 与 [VIDEOS]，本枚举项仅用于反序列化与恢复历史归档，
     * 避免旧版目录清单解析失败。
     */
    @Deprecated(
        message = "旧归档兼容项，新建备份请使用 PHOTOS 与 VIDEOS",
        replaceWith = ReplaceWith("ExtendedDataType.PHOTOS")
    )
    PHOTOS_VIDEOS("相册照片与视频", false);

    /**
     * 判断当前枚举项是否为历史兼容别名（不应在新建备份选择列表中展示）。
     */
    val isLegacyAlias: Boolean
        get() = this == PHOTOS_VIDEOS

    /**
     * 判断当前枚举项是否属于相册媒体类型（照片、视频或历史合并项）。
     */
    val isMediaType: Boolean
        get() = this == PHOTOS || this == VIDEOS || this == PHOTOS_VIDEOS

    companion object {
        /**
         * 面向新建备份流程的可选扩展数据类型列表（已过滤历史兼容项 [PHOTOS_VIDEOS]）。
         */
        val selectableEntries: List<ExtendedDataType>
            get() = entries.filterNot { it.isLegacyAlias }

        /**
         * 将可能包含历史合并项的扩展数据类型展开为实际执行类型列表。
         *
         * 例如将旧版 [PHOTOS_VIDEOS] 映射为 `[PHOTOS, VIDEOS]`，其余类型保持原样返回。
         *
         * @param type 待展开的扩展数据类型。
         * @return 展开后的标准扩展数据类型列表。
         */
        fun expandLegacyType(type: ExtendedDataType): List<ExtendedDataType> = when (type) {
            PHOTOS_VIDEOS -> listOf(PHOTOS, VIDEOS)
            else -> listOf(type)
        }

        /**
         * 按枚举名称安全解析扩展数据类型，兼容历史 `PHOTOS_VIDEOS` 归档清单与未知值降级。
         *
         * @param raw 持久化清单中的枚举名称字符串。
         * @return 对应的 [ExtendedDataType]，无法识别或空白时返回 `null`。
         */
        fun fromSerializedNameOrNull(raw: String?): ExtendedDataType? {
            val normalized = raw?.trim().orEmpty()
            if (normalized.isEmpty()) return null
            return entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) }
        }
    }
}

/**
 * 单项扩展数据备份或恢复结果。
 *
 * @property type 数据类型。
 * @property success 是否成功。
 * @property itemCount 导出或恢复的条目数。
 * @property filePath 生成或读取的 JSON/配置文件路径。
 * @property message 面向用户的可读结果说明。
 */
data class ExtendedBackupResult(
    val type: ExtendedDataType,
    val success: Boolean,
    val itemCount: Int = 0,
    val filePath: String = "",
    val message: String = ""
)

/**
 * 归档文件内部单条目录或文件项元数据（供归档内容浏览器展示与单文件提取）。
 *
 * @property path 归档内部相对路径。
 * @property size 文件原始大小（字节）。
 * @property isDir 是否为目录条目。
 */
data class ArchiveFileEntry(
    val path: String,
    val size: Long,
    val isDir: Boolean
)

/**
 * 局域网一键换机二维码配对载荷。
 *
 * @property host 接收端局域网 IP。
 * @property port 接收端监听端口。
 * @property code 6 位配对码。
 * @property name 接收端设备名称。
 */
data class QrPairingPayload(
    val host: String,
    val port: Int,
    val code: String,
    val name: String
)

/**
 * 云端 / NAS（WebDAV / SFTP / SMB）远程传输界面状态。
 *
 * @property isTesting 是否正在测试远程连通性。
 * @property isTransferring 是否正在上传或下载。
 * @property lastTestSuccess 最近一次测试是否成功。
 * @property lastTestMessage 最近一次测试结果文案。
 * @property progressFraction 传输进度（0f..1f）。
 * @property bytesTransferred 已传输字节数。
 * @property totalBytes 总字节数。
 * @property speedBytesPerSec 实时速率（字节/秒）。
 * @property statusMessage 当前传输状态提示。
 * @property hasResumeCheckpoint 是否存在可续传的断点状态。
 */
data class CloudUiState(
    val isTesting: Boolean = false,
    val isTransferring: Boolean = false,
    val lastTestSuccess: Boolean? = null,
    val lastTestMessage: String = "",
    val progressFraction: Float = 0f,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val statusMessage: String = "",
    val hasResumeCheckpoint: Boolean = false
)

/**
 * 归档内部浏览器与单文件提取界面状态。
 *
 * @property isLoading 是否正在列出归档内部文件目录。
 * @property targetArchive 当前正在浏览的归档记录。
 * @property entries 归档内部文件与目录条目列表。
 * @property searchQuery 文件列表搜索过滤词。
 * @property extractingPath 当前正在提取的内部文件路径（空闲时为 `null`）。
 * @property lastExtractedPath 最近一次成功提取落盘的本地路径。
 * @property error 列出或提取失败时的错误提示。
 */
data class ArchiveBrowserUiState(
    val isLoading: Boolean = false,
    val targetArchive: ArchiveRecord? = null,
    val entries: List<ArchiveFileEntry> = emptyList(),
    val searchQuery: String = "",
    val extractingPath: String? = null,
    val lastExtractedPath: String? = null,
    val error: String? = null
)

/**
 * 扩展数据在打包/解包 2.5D 动画舞台与队列卡片中的单帧视觉载荷（全内存持有，零磁盘落盘）。
 *
 * - 当相册照片/视频开启模糊缩略图采样并成功解码时，[blurredBitmap] 持有经隐私模糊处理的低分辨率内存位图（如 96×96），
 *   [pixelGrid] 持有由该真实画面提取的 4×4（16 格行优先）不透明 ARGB 像素色阵；
 * - 当关闭缩略图开关、权限不足、无媒体文件或属于非媒体扩展类型时，[blurredBitmap] 为 `null`，
 *   [pixelGrid] 自动回退为对应 [ExtendedDataType] 的专属 4×4 配色网格。
 *
 * @property pixelGrid 行优先 4×4（16 个不透明 ARGB 整数）像素色阵，用于驱动切片粒子与亚克力立方体着色。
 * @property blurredBitmap 经隐私模糊处理的内存缩略图；降级或非媒体类型时为 `null`。
 * @property isVideo 该帧是否来自视频关键帧（用于在舞台预览框与队列卡片右下角叠加播放角标）。
 * @property sourceLabel 可选的语义短标签（如 `"照片"`、`"视频"`、`"联系人"`），严禁包含用户隐私路径或文件名。
 */
data class ExtendedVisualFrame(
    val pixelGrid: List<Int>,
    val blurredBitmap: Bitmap? = null,
    val isVideo: Boolean = false,
    val sourceLabel: String = ""
)

/**
 * 扩展个人与系统数据备份界面状态。
 *
 * @property isRunning 是否正在执行扩展数据导出或恢复。
 * @property results 各数据类型的最近一次执行结果映射。
 * @property statusMessage 当前整体状态提示文案。
 */
data class ExtendedBackupUiState(
    val isRunning: Boolean = false,
    val results: Map<ExtendedDataType, ExtendedBackupResult> = emptyMap(),
    val statusMessage: String = ""
)

/**
 * 工坊应用列表的排序字段枚举。
 *
 * @property label 面向用户的中文排序方式名称。
 */
enum class AppSortField(val label: String) {
    /**
     * 按应用总占用大小（本体 + 数据）排序。
     */
    SIZE("按大小"),

    /**
     * 按应用显示名称字母/拼音顺序排序。
     */
    NAME("按名称")
}

/**
 * 列表排序方向枚举。
 *
 * @property label 面向用户的中文方向标签。
 */
enum class SortDirection(val label: String) {
    /**
     * 降序排列（从大到小 / Z→A）。
     */
    DESC("降序"),

    /**
     * 升序排列（从小到大 / A→Z）。
     */
    ASC("升序")
}

/**
 * 工坊应用列表的分类筛选枚举。
 *
 * @property label 面向用户的中文分类标签。
 */
enum class AppCategory(val label: String) {
    /**
     * 显示全部符合当前配置的应用（含用户、分身及系统应用）。
     */
    ALL("全部"),

    /**
     * 仅显示主空间安装的第三方用户应用。
     */
    USER("用户应用"),

    /**
     * 仅显示非主用户空间（如 MIUI/HyperOS 999、工作资料 10、三星双开等）中的分身应用。
     */
    CLONED("分身应用"),

    /**
     * 仅显示系统预装应用（含可备份私有数据与更新包的数据型系统应用）。
     */
    SYSTEM("系统应用")
}

/**
 * Zstandard 归档压缩等级档位。
 *
 * @property zstdLevel 透传给 Rust Zstandard 编码器的整数压缩等级（1..19）。
 * @property label 面向用户的中文档位名称。
 */
enum class CompressionLevel(val zstdLevel: Int, val label: String) {
    /**
     * 极速档：最低 CPU 开销，适合大容量应用快速打包。
     */
    FAST(1, "极速"),

    /**
     * 均衡档：在压缩体积与打包速度之间取得平衡，作为默认推荐档位。
     */
    BALANCED(6, "均衡"),

    /**
     * 高压缩档：更高压缩率，适合长期冷归档存储。
     */
    ULTRA(14, "高压缩")
}

/**
 * 单次备份流水线的实时阶段枚举，与工坊 2.5D 纸箱打包动画严格对应。
 */
enum class BackupStage {
    /**
     * 空闲待命状态。
     */
    IDLE,

    /**
     * 正在扫描应用安装包与数据文件（触发顶部应用卡片激光扫描光束）。
     */
    SCANNING,

    /**
     * 正在切分并流式压缩写入（驱动 0..64 亚克力体素块抛物线落入左下角立方体）。
     */
    SLICING,

    /**
     * 完整 4×4×4 亚克力立方体抛入右侧敞口卡通纸箱的过渡阶段。
     */
    PACKING_BOX,

    /**
     * 纸箱四片折页合拢、封箱胶带封装并加盖 BLAKE3 校验章阶段。
     */
    SEALING,

    /**
     * 传送带运转将封好的纸箱送出画面并切入下一只新纸箱的阶段。
     */
    DISPATCHING,

    /**
     * 全部选中应用打包完成。
     */
    COMPLETED,

    /**
     * 打包任务因异常中断失败。
     */
    FAILED,

    /**
     * 打包任务已被用户主动取消。
     */
    CANCELLED
}

/**
 * 归档文件完整性校验状态。
 */
enum class VerifyState {
    /**
     * 尚未执行校验。
     */
    UNKNOWN,

    /**
     * 正在执行 BLAKE3 / AEAD 校验。
     */
    VERIFYING,

    /**
     * 校验通过，数据完整未被篡改。
     */
    VALID,

    /**
     * 校验失败，可能存在文件损坏、篡改或解密口令错误。
     */
    CORRUPTED
}

/**
 * 归档还原执行阶段。
 */
enum class RestoreStage {
    /**
     * 空闲状态。
     */
    IDLE,

    /**
     * 正在解包并执行安装/数据恢复。
     */
    RESTORING,

    /**
     * 还原流程执行成功。
     */
    SUCCESS,

    /**
     * 还原流程执行失败。
     */
    FAILED,

    /**
     * 主要数据步骤已完成，但部分附属内容未能恢复。
     */
    PARTIAL,

    /**
     * 归档已交给系统安装器，等待用户在系统界面确认安装。
     */
    WAITING_FOR_INSTALLER
}

/**
 * 单个应用的备份内容范围配置。
 *
 * 允许用户在应用选择页对任意应用细粒度开关「APP本体」与「APP数据」，
 * 支持全量（本体+数据）、仅数据或仅本体三种打包模式。
 *
 * @property includeApk 是否包含主 APK 与所有 Split APK 安装包本体。
 * @property includeData 是否包含应用数据（Root 模式下含 CE/DE 私有数据与外部数据，非 Root 模式下含可读外部数据）。
 */
data class AppBackupScope(
    val includeApk: Boolean = true,
    val includeData: Boolean = true
)

/**
 * 设备上可备份应用的元数据快照。
 *
 * 通过 [appKey]（`"$userId:$packageName"`）区分同一包名在主空间（User 0）与分身空间（如 User 999 / 10）中的独立实例。
 *
 * @property packageName 应用包名。
 * @property appName 应用本地化显示名称。
 * @property versionName 应用可读版本名。
 * @property versionCode 应用数字版本号（长整型）。
 * @property apkPaths 主 APK 及所有 Split APK 的绝对路径列表。
 * @property estimatedSizeBytes 估算的待备份文件总大小（字节，等于 `apkSizeBytes + dataSizeBytes.coerceAtLeast(0L)`）。
 * @property isSystemApp 是否为系统预装应用。
 * @property accentColors 从应用图标提取的 3~4 个高亮 ARGB 颜色值，用于驱动亚克力体素块配色。
 * @property userId 该应用所属的 Android 多用户 ID（主空间为 `0`，分身/工作资料为非零值）。
 * @property userLabel 面向用户的空间标签（例如 `"主空间"`、`"分身 #999"`、`"工作空间 #10"`）。
 * @property isClonedApp 是否为多用户/双开分身应用实例（`userId != 0`）。
 * @property hasPrivateData 是否具备可备份的私有数据（Root 模式下为 `true`）。
 * @property iconPixelGrid 从真实应用图标采样生成的 4×4（16 格行优先）不透明 ARGB 像素色阵，用于驱动实时图标切片与实体亚克力方块。
 * @property apkSizeBytes 应用本体 APK（主 APK + Split APKs）的准确字节大小。
 * @property dataSizeBytes 应用数据目录（CE + DE + 外部数据）的测量字节大小；`-1L` 表示仍在后台异步统计中，`>= 0L` 为已测得大小。
 */
data class AppItem(
    val packageName: String,
    val appName: String,
    val versionName: String,
    val versionCode: Long,
    val apkPaths: List<String>,
    val estimatedSizeBytes: Long,
    val isSystemApp: Boolean,
    val accentColors: List<Int>,
    val userId: Int = 0,
    val userLabel: String = "主空间",
    val isClonedApp: Boolean = false,
    val hasPrivateData: Boolean = false,
    val iconPixelGrid: List<Int> = emptyList(),
    val apkSizeBytes: Long = 0L,
    val dataSizeBytes: Long = -1L
) {
    /**
     * 多用户维度唯一键，格式为 `"$userId:$packageName"`，确保主空间与分身应用可独立勾选和打包。
     */
    val appKey: String
        get() = "$userId:$packageName"
}

/**
 * 应用全局备份配置（由 DataStore Preferences 持久化）。
 *
 * @property oobeCompleted 是否已完成首次启动引导（为 `false` 时展示模式选择引导页）。
 * @property mode 当前选中的备份模式（Root 或无 Root）。
 * @property backupDirPath 本地默认归档输出目录绝对路径。
 * @property backupDirTreeUri 可选的 SAF 目录树 URI。非 Root 模式用于打包完成后的镜像同步，Root 模式可解析为真实外置卷路径并直接落盘。
 * @property compressionLevel Zstandard 压缩等级档位。
 * @property encryptionEnabled 是否开启 ChaCha20-Poly1305 归档加密。
 * @property defaultPassphrase 可选默认加密口令（严禁写入日志）。
 * @property includeSystemApps 应用列表是否包含系统应用。
 * @property themeStyle 当前选中的界面主题风格（默认卡通纸箱工坊，支持切换为 Material Design 3）。
 * @property incrementalEnabled 是否启用基于 Rust BLAKE3 文件指纹的增量备份。
 * @property ftpConfig 远程 FTP 服务器连接与自动上传配置。
 * @property cdcDedupeEnabled 是否启用省空间块级去重仓（FastCDC 内容定义分块去重）。
 * @property scheduleConfig 定时自动增量备份与版本保留策略配置。
 * @property keepAliveConfig 后台保活前台服务开关配置。
 * @property cloudConfig 云端 / NAS（WebDAV / SFTP / SMB）远程备份配置。
 * @property showMediaThumbnailsInAnimation 打包/解包动画中是否显示隐私模糊处理后的真实照片/视频缩略图（默认开启，零落盘）。
 * @property performance 应用备份和批量校验的调度偏好。
 */
data class BackupSettings(
    val oobeCompleted: Boolean = false,
    val mode: BackupMode = BackupMode.NON_ROOT,
    val backupDirPath: String = "",
    val backupDirTreeUri: String? = null,
    val compressionLevel: CompressionLevel = CompressionLevel.BALANCED,
    val encryptionEnabled: Boolean = false,
    val defaultPassphrase: String = "",
    val includeSystemApps: Boolean = false,
    val themeStyle: AppThemeStyle = AppThemeStyle.CARTOON_CRAFT,
    val incrementalEnabled: Boolean = false,
    val ftpConfig: FtpConfig = FtpConfig(),
    val cdcDedupeEnabled: Boolean = false,
    val scheduleConfig: ScheduleBackupConfig = ScheduleBackupConfig(),
    val keepAliveConfig: KeepAliveConfig = KeepAliveConfig(),
    val cloudConfig: CloudRemoteConfig = CloudRemoteConfig(),
    val showMediaThumbnailsInAnimation: Boolean = true,
    val performance: PerformanceConfig = PerformanceConfig()
)

/**
 * 远程 FTP 备份服务器配置（由 DataStore 持久化，密码绝不写入日志）。
 *
 * @property host FTP 服务器地址（域名或 IP）。
 * @property port FTP 端口，默认 21。
 * @property username 登录用户名。
 * @property password 登录密码（持久化时显式 UTF-8 Base64 编码，严禁日志输出）。
 * @property remoteDir 远程备份目录，默认 `"/CrateBackup"`。
 * @property autoUploadAfterBackup 本地打包完成后是否自动通过 Rust FTP 客户端上传归档。
 */
data class FtpConfig(
    val host: String = "",
    val port: Int = 21,
    val username: String = "",
    val password: String = "",
    val remoteDir: String = "/CrateBackup",
    val autoUploadAfterBackup: Boolean = false
)

/**
 * 正在进行的批量备份实时状态快照。
 *
 * @property isRunning 当前是否存在运行中的备份批次。
 * @property currentApp 当前正在打包的应用项。
 * @property currentIndex 当前正在处理的应用序号（从 1 开始，空闲时为 0）。
 * @property totalApps 本批次待处理的应用总数。
 * @property stage 当前所处的打包动画与流水线阶段。
 * @property chunkIndex 当前已完成的逻辑分片数（0..totalChunks）。
 * @property totalChunks 单个应用的总逻辑分片数（默认 64，对应 4×4×4 体素立方体）。
 * @property progressFraction 当前应用的进度比例（0.0f..1.0f）。
 * @property batchProgressFraction 整个批次的进度比例（0.0f..1.0f），由每项的局部进度汇总。
 * @property bytesProcessed 当前应用已处理字节数。
 * @property totalBytes 当前应用总字节数。
 * @property speedBytesPerSec 当前估算处理速度（字节/秒）。
 * @property statusMessage 展示在底部控制栏的实时状态提示文案。
 * @property completedPackages 本批次已成功打包的应用唯一键（`appKey`）集合。
 * @property failedPackages 本批次打包失败的应用唯一键（`appKey`）到错误原因的映射。
 * @property extendedVisualFrames 扩展数据项唯一键（如 `"0:ext.photos"`）到实时采样模糊缩略图帧列表的映射（全内存，任务结束后释放）。
 * @property activeFractions 本批正在打包的各应用实际进度，按应用唯一键索引。
 */
data class ActiveBackupState(
    val isRunning: Boolean = false,
    val currentApp: AppItem? = null,
    val currentIndex: Int = 0,
    val totalApps: Int = 0,
    val stage: BackupStage = BackupStage.IDLE,
    val chunkIndex: Int = 0,
    val totalChunks: Int = 64,
    val progressFraction: Float = 0f,
    val batchProgressFraction: Float = 0f,
    val bytesProcessed: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val statusMessage: String = "",
    val completedPackages: Set<String> = emptySet(),
    val failedPackages: Map<String, String> = emptyMap(),
    val extendedVisualFrames: Map<String, List<ExtendedVisualFrame>> = emptyMap(),
    val activeFractions: Map<String, Float> = emptyMap()
)

/**
 * 纸箱仓库中的单条历史归档记录。
 *
 * @property id 记录唯一标识（由用户空间、包名与时间戳构成）。
 * @property packageName 对应应用包名。
 * @property appName 应用显示名称。
 * @property versionName 备份时的应用版本名。
 * @property backupMode 创建该归档时使用的模式（Root 或无 Root）。
 * @property archivePath 本地归档文件的绝对路径。
 * @property archiveSizeBytes 归档文件体积（字节）。
 * @property blake3Hash 归档文件的 BLAKE3 完整性摘要（十六进制）。
 * @property encrypted 归档是否已加密。
 * @property createdAtEpochMs 归档创建时间戳（毫秒）。
 * @property compressionLevel 创建时采用的压缩档位。
 * @property verifiedState 最近一次完整性校验状态。
 * @property userId 归档对应的 Android 多用户 ID（主空间为 `0`）。
 * @property userLabel 归档对应的空间显示标签（例如 `"主空间"`、`"分身 #999"`）。
 * @property isSystemApp 是否为系统应用归档。
 * @property includesPrivateData 是否包含私有数据目录（CE/DE）。
 * @property preservesLoginMeta 是否采集并封存了登录态恢复元信息（权限列表、UID/SELinux 恢复标记与可选 SSAID）。
 * @property sessionId 该归档所属的备份批次 ID（同一次批量打包共享同一 `sessionId`）。
 * @property sessionLabel 面向用户的批次可读标题（例如 `"2026-12-09 17:15 备份"`）。
 * @property iconPixelGrid 备份时固化的 4×4 图标像素色阵（用于还原拆箱动画中还原真实应用色块）。
 * @property includesApk 归档是否包含应用本体 APK（仅数据备份时为 `false`）。
 * @property isIncremental 该归档是否为增量差异包。
 * @property parentArchiveId 增量归档所依赖的上一级父归档 ID（全量基线包为 `null`）。
 * @property indexPath 与该归档配对的文件指纹索引 JSON 本地路径，用于下一次增量对比。
 * @property skippedFilesCount 本次增量备份跳过未变更文件的数量。
 * @property note 用户为该快照添加的自定义备注（例如 `"刷机前留档"`）。
 * @property isLocked 是否已锁定防误删（锁定后不可删除，也不参与自动过期清理）。
 * @property isCdcSnapshot 该记录是否为省空间块级去重仓快照（`.json` 快照清单）。
 * @property isExtendedData 该记录是否为扩展数据归档（联系人/短信/通话记录/Wi-Fi/桌面布局）。
 * @property extendedDataType 若 [isExtendedData] 为 `true`，指示对应的 [ExtendedDataType] 枚举值。
 */
data class ArchiveRecord(
    val id: String,
    val packageName: String,
    val appName: String,
    val versionName: String,
    val backupMode: BackupMode,
    val archivePath: String,
    val archiveSizeBytes: Long,
    val blake3Hash: String,
    val encrypted: Boolean,
    val createdAtEpochMs: Long,
    val compressionLevel: CompressionLevel,
    val verifiedState: VerifyState = VerifyState.UNKNOWN,
    val userId: Int = 0,
    val userLabel: String = "主空间",
    val isSystemApp: Boolean = false,
    val includesPrivateData: Boolean = false,
    val preservesLoginMeta: Boolean = false,
    val sessionId: String = "",
    val sessionLabel: String = "",
    val iconPixelGrid: List<Int> = emptyList(),
    val includesApk: Boolean = true,
    val isIncremental: Boolean = false,
    val parentArchiveId: String? = null,
    val indexPath: String? = null,
    val skippedFilesCount: Int = 0,
    val note: String = "",
    val isLocked: Boolean = false,
    val isCdcSnapshot: Boolean = false,
    val isExtendedData: Boolean = false,
    val extendedDataType: ExtendedDataType? = null
)

/**
 * 局域网自动发现的远端 CrateBackup 设备信息。
 *
 * @property deviceName 远端设备名称。
 * @property host 远端局域网 IP 地址。
 * @property port 远端 `CBL2` TCP 接收端口。
 * @property source 发现来源标签（`"NSD"`、`"UDP"` 或 `"二维码"`）。
 * @property latencyMs 最近一次 TCP 连通性探测耗时（毫秒），未探测或不可达时为 `null`。
 * @property reachable 最近一次连通性探测是否可达（未探测时为 `null`）。
 * @property directConnectSupported 对端是否声明支持同局域网免配对码直连。
 */
data class LanPeer(
    val deviceName: String,
    val host: String,
    val port: Int,
    val source: String,
    val latencyMs: Long? = null,
    val reachable: Boolean? = null,
    val directConnectSupported: Boolean = false
)

/**
 * 可选 Wi-Fi Direct（P2P）周边直连设备摘要。
 *
 * @property deviceName 设备展示名称。
 * @property deviceAddress P2P MAC 地址。
 * @property statusLabel 可读状态标签（如 `"可连接"` / `"已连接"`）。
 */
data class WifiDirectPeer(
    val deviceName: String,
    val deviceAddress: String,
    val statusLabel: String
)

/**
 * 局域网自动发现与 P2P 高速互传界面状态。
 *
 * @property isScanning 是否正在扫描局域网设备（NSD + UDP）。
 * @property isReceiving 本机是否正在监听接收局域网传来的归档。
 * @property isSending 本机是否正在向远端发送归档。
 * @property isConnecting 是否正在建立 TCP / `CBL2` 握手连接（首字节到达前展示专属连接动画）。
 * @property isReconnecting 发送中途断开后是否正在执行自动重连与断点续传。
 * @property reconnectAttempt 当前自动重连次数（`1..maxReconnectAttempts`，空闲为 `0`）。
 * @property maxReconnectAttempts 单文件允许的最大自动重连次数。
 * @property isProbingPeer 是否正在探测目标设备 TCP 连通性。
 * @property localIp 本机当前局域网 IPv4 地址。
 * @property listenPort 本机 `CBL2` 接收端监听端口。
 * @property pairingCode 本机持久化保存的 6 位安全配对码（仅用户手动刷新时更换）。
 * @property allowDirectLan 本机接收端是否允许同局域网免配对码直连。
 * @property wifiDirectEnabled 是否开启可选 Wi-Fi Direct 点对点直连通道（默认关闭）。
 * @property wifiDirectConnected 当前是否已建立 Wi-Fi Direct 直连组。
 * @property wifiDirectIsGroupOwner 当前本机是否为 Wi-Fi Direct 组长（接收端托管热点组）。
 * @property wifiDirectGroupOwnerIp 直连组长 IP（通常 `192.168.49.1`）。
 * @property wifiDirectStatus 直连通道当前可读状态文案。
 * @property wifiDirectPeers 扫描到的周边 Wi-Fi Direct 设备列表。
 * @property pinnedPeer 用户选定并固定的目标设备（跨刷新与重启保留，直到用户显式取消）。
 * @property targetHost 当前发送目标 IP（与固定设备或手动输入同步）。
 * @property targetPort 当前发送目标端口。
 * @property targetPairingCode 当前持久化的目标 6 位配对码（留空表示对自动发现设备走免配对码直连）。
 * @property discoveredPeers 已去重的局域网可见设备列表。
 * @property progressFraction 当前收发进度（0f..1f）。
 * @property bytesTransferred 当前已传输字节数。
 * @property totalBytes 当前任务总字节数。
 * @property speedBytesPerSec 底层最新瞬时传输速率（字节/秒）。
 * @property displaySpeedBytesPerSec 经过 EMA 低通平滑与 650ms 节流后的稳定展示速率（字节/秒）。
 * @property statusMessage 面向用户的实时状态提示。
 * @property lastReceivedPath 最近一次成功接收并校验通过的归档路径。
 */
data class LanTransferState(
    val isScanning: Boolean = false,
    val isReceiving: Boolean = false,
    val isSending: Boolean = false,
    val isConnecting: Boolean = false,
    val isReconnecting: Boolean = false,
    val reconnectAttempt: Int = 0,
    val maxReconnectAttempts: Int = 5,
    val isProbingPeer: Boolean = false,
    val localIp: String = "",
    val listenPort: Int = 45872,
    val pairingCode: String = "642819",
    val allowDirectLan: Boolean = true,
    val wifiDirectEnabled: Boolean = false,
    val wifiDirectConnected: Boolean = false,
    val wifiDirectIsGroupOwner: Boolean = false,
    val wifiDirectGroupOwnerIp: String = "",
    val wifiDirectStatus: String = "默认关闭（按需开启点对点直连）",
    val wifiDirectPeers: List<WifiDirectPeer> = emptyList(),
    val pinnedPeer: LanPeer? = null,
    val targetHost: String = "",
    val targetPort: Int = 45872,
    val targetPairingCode: String = "",
    val discoveredPeers: List<LanPeer> = emptyList(),
    val progressFraction: Float = 0f,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val displaySpeedBytesPerSec: Long = 0L,
    val statusMessage: String = "",
    val lastReceivedPath: String? = null
)

/**
 * FTP 远程备份连接测试与上传/下载界面状态。
 *
 * @property isTesting 是否正在测试 FTP 服务器连通性。
 * @property isTransferring 是否正在执行 FTP 上传或下载。
 * @property lastTestSuccess 最近一次连通性测试是否通过（未测为 `null`）。
 * @property lastTestMessage 最近一次测试的延迟或错误说明。
 * @property progressFraction 当前上传/下载进度（0f..1f）。
 * @property bytesTransferred 已传输字节数。
 * @property totalBytes 总字节数。
 * @property speedBytesPerSec 实时传输速率（字节/秒）。
 * @property statusMessage 当前传输状态提示文案。
 */
data class FtpUiState(
    val isTesting: Boolean = false,
    val isTransferring: Boolean = false,
    val lastTestSuccess: Boolean? = null,
    val lastTestMessage: String = "",
    val progressFraction: Float = 0f,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val statusMessage: String = ""
)

/**
 * 单项 Rust 性能压测结果条目。
 *
 * @property suite 压测套件名称（`local_full`、`incremental`、`ftp`、`lan`）。
 * @property workload 负载类型（`small_files`、`large_files`、`mixed`）。
 * @property filesCount 本次压测处理文件总数。
 * @property totalBytes 原始数据集总字节数。
 * @property outputBytes 输出归档或传输字节数。
 * @property elapsedMs 实际耗时（毫秒）。
 * @property throughputMBps 吞吐速率（MB/s）。
 * @property compressionRatio 压缩率（`outputBytes / totalBytes`）。
 * @property skippedFiles 增量套件跳过的未变更文件数。
 * @property blake3Verified BLAKE3 完整性校验是否通过。
 */
data class BenchmarkEntry(
    val suite: String,
    val workload: String,
    val filesCount: Int,
    val totalBytes: Long,
    val outputBytes: Long,
    val elapsedMs: Long,
    val throughputMBps: Double,
    val compressionRatio: Double,
    val skippedFiles: Int,
    val blake3Verified: Boolean
)

/**
 * 性能实验室（Benchmark Lab）界面状态。
 *
 * @property isRunning 压测是否正在后台运行。
 * @property selectedSuite 当前选中的压测套件。
 * @property selectedWorkload 当前选中的负载模型。
 * @property selectedScale 当前选中的数据规模（`quick` 或 `standard`）。
 * @property progressFraction 压测总体进度（0f..1f）。
 * @property statusMessage 压测状态提示。
 * @property totalElapsedMs 最近一次完整压测总耗时（毫秒）。
 * @property results 结构化压测指标列表。
 * @property error 失败时的错误原因。
 */
data class BenchmarkUiState(
    val isRunning: Boolean = false,
    val selectedSuite: String = "all",
    val selectedWorkload: String = "all",
    val selectedScale: String = "quick",
    val progressFraction: Float = 0f,
    val statusMessage: String = "",
    val totalElapsedMs: Long = 0L,
    val results: List<BenchmarkEntry> = emptyList(),
    val error: String? = null
)

/**
 * 按备份批次聚合的历史备份会话模型。
 *
 * 将同一次批量打包产出的多个 [ArchiveRecord] 聚合为一张可展开、可默认全选批量还原的批次卡片；
 * 对于旧版未写入 `sessionId` 的历史归档，自动按创建日期分桶兼容归组。
 *
 * @property sessionId 批次唯一标识。
 * @property label 面向用户的批次显示标题（如 `"2026-12-09 17:15 备份"`）。
 * @property createdAtEpochMs 批次创建时间（取批次内最新归档时间戳，毫秒）。
 * @property backupMode 批次主备份模式（若含 Root 归档则标为 [BackupMode.ROOT]）。
 * @property archives 该批次包含的全部归档记录列表。
 * @property totalSizeBytes 该批次所有归档文件的总体积（字节）。
 * @property encryptedCount 该批次中启用了加密的归档数量。
 */
data class BackupSession(
    val sessionId: String,
    val label: String,
    val createdAtEpochMs: Long,
    val backupMode: BackupMode,
    val archives: List<ArchiveRecord>,
    val totalSizeBytes: Long,
    val encryptedCount: Int,
    val failedApps: List<BackupFailureRecord> = emptyList()
)

/**
 * 保留在恢复仓库中的备份失败记录，方便用户查看未能生成归档的应用及其原因。
 */
data class BackupFailureRecord(
    val appKey: String,
    val packageName: String,
    val appName: String,
    val userId: Int,
    val userLabel: String,
    val sessionId: String,
    val sessionLabel: String,
    val createdAtEpochMs: Long,
    val backupMode: BackupMode,
    val reason: String,
    val possibleCause: String
)

/**
 * 纸箱仓库单条及批量还原任务的界面状态。
 *
 * 以本批归档快照和各自真实进度驱动多工位拆箱，任务完成顺序不影响归档身份。
 *
 * @property stage 当前还原阶段。
 * @property isRunning 后台还原引擎是否仍在运行。
 * @property targetArchiveId 正在还原或最近一次还原的目标归档 ID。
 * @property currentArchive 当前后台正在解包/还原的归档记录。
 * @property currentIndex 已领取的任务数，终态仅包含已取得结果的任务。
 * @property totalCount 本次批量还原选中的归档总数。
 * @property progressFraction 总体或当前归档的还原进度比例（0.0f..1.0f）。
 * @property message 面向用户的还原状态说明。
 * @property completedIds 本批次已成功还原的归档 ID 集合。
 * @property failedIds 本批次还原失败的归档 ID 到错误原因的映射。
 * @property warningIds 主恢复步骤完成但附属内容未完成的归档 ID 到说明的映射。
 * @property awaitingInstallerIds 已移交系统安装器、尚无最终安装结果的归档 ID 到提示的映射。
 * @property bytesRestored 已成功还原的归档大小之和，不计入失败和正在解包的项目。
 * @property totalBytes 本批次选中归档的总字节数。
 * @property isEngineFinished 后台还原引擎是否已全部结束（用于提示前端可跳过剩余追赶动画）。
 * @property extendedVisualFrames 归档 ID 到解包期间采样的预览帧列表，任务结束后释放。
 * @property batchArchives 启动时的有序归档列表，不因仓库刷新改变正在展示的队列。
 * @property activeFractions 按归档 ID 记录实时进度，只包含正在运行的项。
 * @property isCancelling 是否已停止派发并等待正在执行的事务收尾。
 */
data class RestoreUiState(
    val stage: RestoreStage = RestoreStage.IDLE,
    val isRunning: Boolean = false,
    val targetArchiveId: String? = null,
    val currentArchive: ArchiveRecord? = null,
    val currentIndex: Int = 0,
    val totalCount: Int = 0,
    val progressFraction: Float = 0f,
    val message: String = "",
    val completedIds: Set<String> = emptySet(),
    val failedIds: Map<String, String> = emptyMap(),
    val warningIds: Map<String, String> = emptyMap(),
    val awaitingInstallerIds: Map<String, String> = emptyMap(),
    val bytesRestored: Long = 0L,
    val totalBytes: Long = 0L,
    val isEngineFinished: Boolean = false,
    val extendedVisualFrames: Map<String, List<ExtendedVisualFrame>> = emptyMap(),
    val batchArchives: List<ArchiveRecord> = emptyList(),
    val activeFractions: Map<String, Float> = emptyMap(),
    val isCancelling: Boolean = false
)
