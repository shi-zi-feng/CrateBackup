package io.cratebackup.app.domain

/**
 * 备份运行模式。
 *
 * 决定 CrateBackup 在扫描、打包与还原应用时是否通过 `su` 权限访问私有数据目录 `/data/user/<uid>` 与 `/data/user_de/<uid>`。
 */
enum class BackupMode {
    /**
     * Root 全量模式：备份与还原 APK、Split APK、CE/DE 私有数据、多用户分身应用、系统应用及外部数据，并保留登录态元信息。
     */
    ROOT,

    /**
     * 无 Root 轻享模式：备份与还原 APK、Split APK 以及可读的外部存储数据，还原时调起系统安装器。
     */
    NON_ROOT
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
    FAILED
}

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
 * @property estimatedSizeBytes 估算的待备份文件总大小（字节）。
 * @property isSystemApp 是否为系统预装应用。
 * @property accentColors 从应用图标提取的 3~4 个高亮 ARGB 颜色值，用于驱动亚克力体素块配色。
 * @property userId 该应用所属的 Android 多用户 ID（主空间为 `0`，分身/工作资料为非零值）。
 * @property userLabel 面向用户的空间标签（例如 `"主空间"`、`"分身 #999"`、`"工作空间 #10"`）。
 * @property isClonedApp 是否为多用户/双开分身应用实例（`userId != 0`）。
 * @property hasPrivateData 是否具备可备份的私有数据（Root 模式下为 `true`）。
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
    val hasPrivateData: Boolean = false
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
 * @property backupDirTreeUri 可选的 SAF 目录树 URI，用于在打包完成后额外镜像同步到用户选定目录。
 * @property compressionLevel Zstandard 压缩等级档位。
 * @property encryptionEnabled 是否开启 ChaCha20-Poly1305 归档加密。
 * @property defaultPassphrase 可选默认加密口令（严禁写入日志）。
 * @property includeSystemApps 应用列表是否包含系统应用。
 */
data class BackupSettings(
    val oobeCompleted: Boolean = false,
    val mode: BackupMode = BackupMode.NON_ROOT,
    val backupDirPath: String = "",
    val backupDirTreeUri: String? = null,
    val compressionLevel: CompressionLevel = CompressionLevel.BALANCED,
    val encryptionEnabled: Boolean = false,
    val defaultPassphrase: String = "",
    val includeSystemApps: Boolean = false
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
 * @property bytesProcessed 当前应用已处理字节数。
 * @property totalBytes 当前应用总字节数。
 * @property speedBytesPerSec 当前估算处理速度（字节/秒）。
 * @property statusMessage 展示在底部控制栏的实时状态提示文案。
 * @property completedPackages 本批次已成功打包的应用唯一键（`appKey`）集合。
 * @property failedPackages 本批次打包失败的应用唯一键（`appKey`）到错误原因的映射。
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
    val bytesProcessed: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val statusMessage: String = "",
    val completedPackages: Set<String> = emptySet(),
    val failedPackages: Map<String, String> = emptyMap()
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
    val preservesLoginMeta: Boolean = false
)

/**
 * 纸箱仓库还原任务的界面状态。
 *
 * @property stage 当前还原阶段。
 * @property targetArchiveId 正在还原或最近一次还原的目标归档 ID。
 * @property progressFraction 还原进度比例（0.0f..1.0f）。
 * @property message 面向用户的还原状态说明。
 */
data class RestoreUiState(
    val stage: RestoreStage = RestoreStage.IDLE,
    val targetArchiveId: String? = null,
    val progressFraction: Float = 0f,
    val message: String = ""
)
