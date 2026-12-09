package io.cratebackup.app.domain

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
    FAILED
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
 * @property backupDirTreeUri 可选的 SAF 目录树 URI，用于在打包完成后额外镜像同步到用户选定目录。
 * @property compressionLevel Zstandard 压缩等级档位。
 * @property encryptionEnabled 是否开启 ChaCha20-Poly1305 归档加密。
 * @property defaultPassphrase 可选默认加密口令（严禁写入日志）。
 * @property includeSystemApps 应用列表是否包含系统应用。
 * @property themeStyle 当前选中的界面主题风格（默认卡通纸箱工坊，支持切换为 Material Design 3）。
 * @property incrementalEnabled 是否启用基于 Rust BLAKE3 文件指纹的增量备份。
 * @property ftpConfig 远程 FTP 服务器连接与自动上传配置。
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
    val ftpConfig: FtpConfig = FtpConfig()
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
 * @property sessionId 该归档所属的备份批次 ID（同一次批量打包共享同一 `sessionId`）。
 * @property sessionLabel 面向用户的批次可读标题（例如 `"2026-12-09 17:15 备份"`）。
 * @property iconPixelGrid 备份时固化的 4×4 图标像素色阵（用于还原拆箱动画中还原真实应用色块）。
 * @property includesApk 归档是否包含应用本体 APK（仅数据备份时为 `false`）。
 * @property isIncremental 该归档是否为增量差异包。
 * @property parentArchiveId 增量归档所依赖的上一级父归档 ID（全量基线包为 `null`）。
 * @property indexPath 与该归档配对的文件指纹索引 JSON 本地路径，用于下一次增量对比。
 * @property skippedFilesCount 本次增量备份跳过未变更文件的数量。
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
    val skippedFilesCount: Int = 0
)

/**
 * 局域网自动发现的远端 CrateBackup 设备信息。
 *
 * @property deviceName 远端设备名称。
 * @property host 远端局域网 IP 地址。
 * @property port 远端 `CBL1` TCP 接收端口。
 * @property source 发现来源标签（`"NSD"` 或 `"UDP"`）。
 */
data class LanPeer(
    val deviceName: String,
    val host: String,
    val port: Int,
    val source: String
)

/**
 * 局域网自动发现与 P2P 高速互传界面状态。
 *
 * @property isScanning 是否正在扫描局域网设备（NSD + UDP）。
 * @property isReceiving 本机是否正在监听接收局域网传来的归档。
 * @property isSending 本机是否正在向远端发送归档。
 * @property localIp 本机当前局域网 IPv4 地址。
 * @property listenPort 本机 `CBL1` 接收端监听端口。
 * @property pairingCode 本机随机生成的 6 位安全配对码。
 * @property discoveredPeers 已去重的局域网可见设备列表。
 * @property progressFraction 当前收发进度（0f..1f）。
 * @property bytesTransferred 当前已传输字节数。
 * @property totalBytes 当前任务总字节数。
 * @property speedBytesPerSec 当前实时传输速率（字节/秒）。
 * @property statusMessage 面向用户的实时状态提示。
 * @property lastReceivedPath 最近一次成功接收并校验通过的归档路径。
 */
data class LanTransferState(
    val isScanning: Boolean = false,
    val isReceiving: Boolean = false,
    val isSending: Boolean = false,
    val localIp: String = "",
    val listenPort: Int = 45872,
    val pairingCode: String = "642819",
    val discoveredPeers: List<LanPeer> = emptyList(),
    val progressFraction: Float = 0f,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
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
    val encryptedCount: Int
)

/**
 * 纸箱仓库单条及批量还原任务的界面状态。
 *
 * 支持驱动前端独立的逆向“拆箱还原”连续动画队列与“后台已全部恢复·跳过动画”交互。
 *
 * @property stage 当前还原阶段。
 * @property isRunning 后台还原引擎是否仍在运行。
 * @property targetArchiveId 正在还原或最近一次还原的目标归档 ID。
 * @property currentArchive 当前后台正在解包/还原的归档记录。
 * @property currentIndex 当前已处理到的第几个应用（1-based，空闲时为 0）。
 * @property totalCount 本次批量还原选中的归档总数。
 * @property progressFraction 总体或当前归档的还原进度比例（0.0f..1.0f）。
 * @property message 面向用户的还原状态说明。
 * @property completedIds 本批次已成功还原的归档 ID 集合。
 * @property failedIds 本批次还原失败的归档 ID 到错误原因的映射。
 * @property bytesRestored 本批次累计已还原的归档字节数。
 * @property totalBytes 本批次选中归档的总字节数。
 * @property isEngineFinished 后台还原引擎是否已全部结束（用于提示前端可跳过剩余追赶动画）。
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
    val bytesRestored: Long = 0L,
    val totalBytes: Long = 0L,
    val isEngineFinished: Boolean = false
)
