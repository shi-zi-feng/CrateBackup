package io.cratebackup.app.nativebridge

import io.cratebackup.app.data.WebDavEndpoint
import io.cratebackup.app.data.WebDavTlsClient
import io.cratebackup.app.data.WebDavTlsErrorFormatter
import io.cratebackup.app.domain.ArchiveFileEntry
import io.cratebackup.app.domain.BenchmarkEntry
import io.cratebackup.app.domain.LanPeer
import org.json.JSONException
import org.json.JSONObject

/**
 * Rust 创建备份接口的结构化解析结果。
 *
 * @property ok 是否打包成功。
 * @property cancelled 是否因用户主动取消而终止。
 * @property archivePath 成功时的输出归档路径。
 * @property archiveSize 成功时的归档文件字节数。
 * @property blake3 成功时计算得到的归档文件 BLAKE3 十六进制摘要。
 * @property encrypted 归档是否已启用 ChaCha20-Poly1305 加密。
 * @property filesCount 实际写入归档的文件数量。
 * @property elapsedMs 底层耗时（毫秒）。
 * @property error 失败时的可读错误描述。
 */
data class NativeCreateBackupResult(
    val ok: Boolean,
    val cancelled: Boolean = false,
    val archivePath: String = "",
    val archiveSize: Long = 0L,
    val blake3: String = "",
    val encrypted: Boolean = false,
    val filesCount: Int = 0,
    val elapsedMs: Long = 0L,
    val error: String? = null
)

/**
 * Rust 增量备份接口的结构化解析结果。
 *
 * @property ok 是否打包成功。
 * @property cancelled 是否因取消中止。
 * @property archivePath 输出归档路径。
 * @property archiveSize 输出归档字节数。
 * @property blake3 归档 BLAKE3 摘要。
 * @property encrypted 是否加密。
 * @property filesCount 本次实际打包的新增/变更文件数。
 * @property skippedFiles 与基线指纹一致而跳过的文件数。
 * @property totalScannedFiles 扫描的总文件数。
 * @property savedBytes 跳过未变更文件节省的原始字节数。
 * @property elapsedMs 耗时（毫秒）。
 * @property avgSpeedBytesPerSec 平均处理速率（字节/秒）。
 * @property isIncremental 是否产出了增量差异包（首次无基线时为 `false`）。
 * @property error 失败错误说明。
 */
data class IncrementalBackupResult(
    val ok: Boolean,
    val cancelled: Boolean = false,
    val archivePath: String = "",
    val archiveSize: Long = 0L,
    val blake3: String = "",
    val encrypted: Boolean = false,
    val filesCount: Int = 0,
    val skippedFiles: Int = 0,
    val totalScannedFiles: Int = 0,
    val savedBytes: Long = 0L,
    val elapsedMs: Long = 0L,
    val avgSpeedBytesPerSec: Long = 0L,
    val isIncremental: Boolean = false,
    val error: String? = null
)

/**
 * Rust 增量链还原接口的结构化解析结果。
 *
 * @property ok 是否还原成功。
 * @property cancelled 是否因取消中止。
 * @property filesRestored 还原文件总数。
 * @property bytesRestored 还原总字节数。
 * @property deletedApplied 根据增量删除清单移除的历史文件数。
 * @property manifestJson 最终目标归档内的 `manifest.json` 文本。
 * @property elapsedMs 耗时（毫秒）。
 * @property avgSpeedBytesPerSec 平均吞吐速率（字节/秒）。
 * @property error 失败错误说明。
 */
data class IncrementalRestoreResult(
    val ok: Boolean,
    val cancelled: Boolean = false,
    val filesRestored: Int = 0,
    val bytesRestored: Long = 0L,
    val deletedApplied: Int = 0,
    val manifestJson: String? = null,
    val elapsedMs: Long = 0L,
    val avgSpeedBytesPerSec: Long = 0L,
    val error: String? = null
)

/**
 * Rust 归档完整性校验接口的结构化解析结果。
 *
 * @property ok 调用流程本身是否正常完成。
 * @property valid 归档文件是否通过 BLAKE3/AEAD 完整性校验。
 * @property actualBlake3 实际计算出的 BLAKE3 摘要。
 * @property manifestJson 若校验成功则包含包内读取的 `manifest.json` 文本。
 * @property encrypted 该归档是否为加密包。
 * @property error 校验失败或解析异常时的错误说明。
 */
data class NativeVerifyArchiveResult(
    val ok: Boolean,
    val valid: Boolean,
    val actualBlake3: String = "",
    val manifestJson: String? = null,
    val encrypted: Boolean = false,
    val error: String? = null
)

/**
 * Rust 归档解包还原接口的结构化解析结果。
 *
 * @property ok 是否还原解包成功。
 * @property cancelled 是否因取消而中止。
 * @property filesRestored 解包还原的文件数量。
 * @property bytesRestored 解包还原的字节总数。
 * @property manifestJson 包内附带的清单 JSON 内容。
 * @property elapsedMs 底层解包耗时（毫秒）。
 * @property error 失败时的错误说明。
 */
data class NativeRestoreBackupResult(
    val ok: Boolean,
    val cancelled: Boolean = false,
    val filesRestored: Int = 0,
    val bytesRestored: Long = 0L,
    val manifestJson: String? = null,
    val elapsedMs: Long = 0L,
    val error: String? = null
)

/**
 * Rust FTP 连接测试结构化结果。
 *
 * @property ok 连接与登录是否成功。
 * @property latencyMs 握手耗时（毫秒）。
 * @property serverBanner 服务端欢迎标语。
 * @property error 失败原因说明。
 */
data class FtpTestResult(
    val ok: Boolean,
    val latencyMs: Long = 0L,
    val serverBanner: String = "",
    val error: String? = null
)

/**
 * Rust FTP 上传/下载及局域网发送的通用传输统计结果。
 *
 * @property ok 传输是否成功完成。
 * @property cancelled 是否因取消中止。
 * @property bytesTransferred 实际传输字节数。
 * @property elapsedMs 耗时（毫秒）。
 * @property avgSpeedBytesPerSec 平均吞吐速率（字节/秒）。
 * @property blake3 传输数据流 BLAKE3 摘要。
 * @property remotePath FTP 远程路径或本地输出路径。
 * @property peerAck 局域网对端是否返回 `OK` 校验确认。
 * @property error 失败错误说明。
 */
data class TransferStatsResult(
    val ok: Boolean,
    val cancelled: Boolean = false,
    val bytesTransferred: Long = 0L,
    val elapsedMs: Long = 0L,
    val avgSpeedBytesPerSec: Long = 0L,
    val blake3: String = "",
    val remotePath: String = "",
    val peerAck: Boolean = false,
    val error: String? = null
)

/**
 * Rust 局域网 `CBL1` 单次接收端结果。
 *
 * @property ok 是否成功接收并校验通过。
 * @property cancelled 是否因取消或超时中止。
 * @property boundPort 实际绑定的本地监听端口。
 * @property savedFilePath 原子落盘后的本地文件路径。
 * @property fileName 接收到的文件名。
 * @property bytesTransferred 接收总字节数。
 * @property elapsedMs 耗时（毫秒）。
 * @property avgSpeedBytesPerSec 平均接收速率（字节/秒）。
 * @property blake3 校验通过的 BLAKE3 摘要。
 * @property error 失败或超时说明。
 */
data class LanReceiveResult(
    val ok: Boolean,
    val cancelled: Boolean = false,
    val boundPort: Int = 0,
    val savedFilePath: String = "",
    val fileName: String = "",
    val bytesTransferred: Long = 0L,
    val elapsedMs: Long = 0L,
    val avgSpeedBytesPerSec: Long = 0L,
    val blake3: String = "",
    val error: String? = null
)

/**
 * Rust 4 套件合成数据集性能压测总报告。
 *
 * @property ok 压测是否正常完成。
 * @property scale 压测规模（`quick` 或 `standard`）。
 * @property totalElapsedMs 全部套件总耗时（毫秒）。
 * @property results 各套件 × 各负载模型的详细指标列表。
 * @property rawJson Rust 原始 JSON 报告文本（便于持久化到缓存文件）。
 * @property error 失败错误说明。
 */
data class BenchmarkSuiteReport(
    val ok: Boolean,
    val scale: String = "quick",
    val totalElapsedMs: Long = 0L,
    val results: List<BenchmarkEntry> = emptyList(),
    val rawJson: String = "",
    val error: String? = null
)

/**
 * Rust FastCDC 块级去重快照创建结果。
 *
 * @property ok 是否创建成功。
 * @property cancelled 是否因取消中止。
 * @property snapshotPath 生成的快照清单 `.json` 路径。
 * @property snapshotId 快照唯一标识。
 * @property snapshotBlake3 快照 JSON 的实际摘要，旧引擎未返回时为空。
 * @property totalLogicalBytes 原始逻辑总字节数。
 * @property newChunkBytes 本次新写入去重仓的压缩块字节数。
 * @property dedupSavedBytes 通过跨版本/跨应用复用块节省的字节数。
 * @property reusedChunks 复用的已有块数量。
 * @property newChunks 新写入的块数量。
 * @property elapsedMs 耗时（毫秒）。
 * @property avgSpeedBytesPerSec 平均吞吐速率（字节/秒）。
 * @property error 失败错误说明。
 */
data class CdcSnapshotResult(
    val ok: Boolean,
    val cancelled: Boolean = false,
    val snapshotPath: String = "",
    val snapshotId: String = "",
    val snapshotBlake3: String = "",
    val totalLogicalBytes: Long = 0L,
    val newChunkBytes: Long = 0L,
    val dedupSavedBytes: Long = 0L,
    val reusedChunks: Int = 0,
    val newChunks: Int = 0,
    val elapsedMs: Long = 0L,
    val avgSpeedBytesPerSec: Long = 0L,
    val error: String? = null
)

/**
 * Rust FastCDC 去重仓冗余块回收（GC）结果。
 *
 * @property ok 是否清理成功。
 * @property deletedChunks 删除的孤立块数量。
 * @property reclaimedBytes 回收的存储字节数。
 * @property remainingChunks 剩余活跃块数量。
 * @property error 失败错误说明。
 */
data class CdcPruneResult(
    val ok: Boolean,
    val deletedChunks: Int = 0,
    val reclaimedBytes: Long = 0L,
    val remainingChunks: Int = 0,
    val error: String? = null
)

/**
 * Rust 归档内部文件列表查询结果。
 *
 * @property ok 是否列出成功。
 * @property entries 归档内部条目列表。
 * @property error 失败错误说明。
 */
data class ArchiveListEntriesResult(
    val ok: Boolean,
    val entries: List<ArchiveFileEntry> = emptyList(),
    val error: String? = null
)

/**
 * Rust 单文件提取结果。
 *
 * @property ok 是否提取成功。
 * @property outputPath 提取后的本地文件路径。
 * @property bytesExtracted 提取字节数。
 * @property error 失败错误说明。
 */
data class ExtractFileResult(
    val ok: Boolean,
    val outputPath: String = "",
    val bytesExtracted: Long = 0L,
    val error: String? = null
)

/**
 * Rust 云端 / NAS（WebDAV / SFTP / SMB）连通性测试结果。
 *
 * @property ok 连接是否成功。
 * @property latencyMs 握手延迟（毫秒）。
 * @property serverBanner 服务端标识或提示。
 * @property error 失败错误说明。
 */
data class CloudTestResult(
    val ok: Boolean,
    val latencyMs: Long = 0L,
    val serverBanner: String = "",
    val error: String? = null
)

/**
 * Rust 云端 / NAS 上传或下载结果（含断点续传恢复标识）。
 *
 * @property ok 是否传输成功。
 * @property cancelled 是否因取消中止。
 * @property bytesTransferred 传输字节数。
 * @property resumedFromOffset 是否从断点续传偏移恢复。
 * @property elapsedMs 耗时（毫秒）。
 * @property avgSpeedBytesPerSec 平均速率（字节/秒）。
 * @property blake3 完整性摘要。
 * @property error 失败错误说明。
 */
data class CloudTransferResult(
    val ok: Boolean,
    val cancelled: Boolean = false,
    val bytesTransferred: Long = 0L,
    val resumedFromOffset: Long = 0L,
    val elapsedMs: Long = 0L,
    val avgSpeedBytesPerSec: Long = 0L,
    val blake3: String = "",
    val error: String? = null
)

/**
 * 原生备份、传输与压测引擎抽象接口，用于在业务管道中解耦 JNI 调用并支持 JVM 单元测试替身。
 */
interface BackupNativeEngine {

    /**
     * 获取引擎版本信息；若原生库不可用则返回可读的降级说明。
     *
     * @return 引擎版本字符串。
     */
    fun engineVersion(): String

    /**
     * 执行全量归档打包。
     */
    fun createBackup(
        manifestJson: String,
        sourcePaths: List<String>,
        archiveEntries: List<String>,
        outputPath: String,
        compressionLevel: Int,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): NativeCreateBackupResult

    /**
     * 执行基于 BLAKE3 文件指纹的增量归档打包。
     */
    fun createIncrementalBackup(
        manifestJson: String,
        sourcePaths: List<String>,
        archiveEntries: List<String>,
        baseIndexPath: String?,
        outputPath: String,
        indexOutputPath: String,
        compressionLevel: Int,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): IncrementalBackupResult = IncrementalBackupResult(ok = false, error = "未实现增量备份")

    /**
     * 执行归档校验。
     */
    fun verifyArchive(
        archivePath: String,
        expectedBlake3: String?,
        passphrase: String?
    ): NativeVerifyArchiveResult

    /** 带字节进度的校验入口；旧的测试实现和替代引擎可继续实现三参数版本。 */
    fun verifyArchive(
        archivePath: String,
        expectedBlake3: String?,
        passphrase: String?,
        callback: BackupProgressCallback?
    ): NativeVerifyArchiveResult = verifyArchive(archivePath, expectedBlake3, passphrase)

    /**
     * 执行单归档解包还原。
     */
    fun restoreBackup(
        archivePath: String,
        targetDir: String,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): NativeRestoreBackupResult

    /**
     * 按序还原增量归档链（`[base, inc1, ...]`）。
     */
    fun restoreIncrementalChain(
        chainArchivePaths: List<String>,
        targetDir: String,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): IncrementalRestoreResult = IncrementalRestoreResult(ok = false, error = "未实现增量链还原")

    /**
     * 测试 FTP 连接与认证。
     */
    fun ftpTestConnection(
        host: String,
        port: Int,
        username: String,
        password: String,
        remoteDir: String
    ): FtpTestResult = FtpTestResult(ok = false, error = "未实现 FTP 连接测试")

    /**
     * 通过 Rust 高速 FTP 客户端上传文件。
     */
    fun ftpUpload(
        host: String,
        port: Int,
        username: String,
        password: String,
        remoteDir: String,
        localFilePath: String,
        remoteFileName: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): TransferStatsResult = TransferStatsResult(ok = false, error = "未实现 FTP 上传")

    /**
     * 通过 Rust 高速 FTP 客户端下载文件。
     */
    fun ftpDownload(
        host: String,
        port: Int,
        username: String,
        password: String,
        remoteDir: String,
        remoteFileName: String,
        localOutputPath: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): TransferStatsResult = TransferStatsResult(ok = false, error = "未实现 FTP 下载")

    /**
     * 通过 Rust `CBL1` 协议向局域网对端发送文件。
     */
    fun lanSendFile(
        host: String,
        port: Int,
        pairingCode: String,
        localFilePath: String,
        displayFileName: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): TransferStatsResult = TransferStatsResult(ok = false, error = "未实现局域网发送")

    /**
     * 启动 Rust `CBL1` 单次接收端。
     */
    fun lanReceiveOnce(
        bindPort: Int,
        pairingCode: String,
        saveDir: String,
        timeoutMs: Long,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): LanReceiveResult = LanReceiveResult(ok = false, error = "未实现局域网接收")

    /**
     * 通过 Rust UDP 广播扫描局域网接收端。
     */
    fun lanDiscoverUdp(timeoutMs: Long): List<LanPeer> = emptyList()

    /**
     * 通过 Rust UDP 广播本机接收端信标。
     */
    fun lanBroadcastBeacon(
        deviceName: String,
        tcpPort: Int,
        durationMs: Long,
        cancelFlagPath: String
    ): Boolean = false

    /**
     * 运行 Rust 合成数据集 4 套件性能压测。
     */
    fun runBenchmarkSuite(
        workDir: String,
        suite: String,
        workload: String,
        scale: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): BenchmarkSuiteReport = BenchmarkSuiteReport(ok = false, error = "未实现性能压测")

    /**
     * 创建 FastCDC 块级去重快照。
     */
    fun cdcCreateSnapshot(
        vaultDir: String,
        manifestJson: String,
        sourcePaths: List<String>,
        archiveEntries: List<String>,
        compressionLevel: Int,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): CdcSnapshotResult = CdcSnapshotResult(ok = false, error = "未实现去重快照")

    /**
     * 从 FastCDC 去重仓还原快照。
     */
    fun cdcRestoreSnapshot(
        vaultDir: String,
        snapshotPath: String,
        targetDir: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): NativeRestoreBackupResult = NativeRestoreBackupResult(ok = false, error = "未实现去重还原")

    /**
     * 清理 FastCDC 去重仓未引用的冗余块。
     */
    fun cdcPruneVault(
        vaultDir: String,
        keepSnapshotPaths: List<String>
    ): CdcPruneResult = CdcPruneResult(ok = false, error = "未实现去重仓清理")

    /**
     * 列出 `.cbak` 或 CDC 快照内部条目列表。
     */
    fun archiveListEntries(
        archivePath: String,
        passphrase: String?
    ): ArchiveListEntriesResult = ArchiveListEntriesResult(ok = false, error = "未实现归档浏览")

    /**
     * 从 `.cbak` 或 CDC 快照中提取单个文件。
     */
    fun archiveExtractFile(
        archivePath: String,
        entryPath: String,
        outputPath: String,
        passphrase: String?
    ): ExtractFileResult = ExtractFileResult(ok = false, error = "未实现单文件提取")

    /**
     * 测试 WebDAV / SFTP / SMB 远程连接。
     */
    fun cloudTestConnection(
        protocol: String,
        host: String,
        port: Int,
        username: String,
        password: String,
        remotePath: String,
        useTls: Boolean
    ): CloudTestResult = CloudTestResult(ok = false, error = "未实现远程测试")

    /**
     * 上传归档至 WebDAV / SFTP / SMB（支持断点续传）。
     */
    fun cloudUpload(
        protocol: String,
        host: String,
        port: Int,
        username: String,
        password: String,
        remotePath: String,
        useTls: Boolean,
        localFilePath: String,
        remoteFileName: String,
        resumeStatePath: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): CloudTransferResult = CloudTransferResult(ok = false, error = "未实现远程上传")

    /**
     * 从 WebDAV / SFTP / SMB 下载归档（支持断点续传）。
     */
    fun cloudDownload(
        protocol: String,
        host: String,
        port: Int,
        username: String,
        password: String,
        remotePath: String,
        useTls: Boolean,
        remoteFileName: String,
        localOutputPath: String,
        resumeStatePath: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): CloudTransferResult = CloudTransferResult(ok = false, error = "未实现远程下载")

    /**
     * 调用 Rust 应用数据统计引擎解析并融合系统存储统计与兜底扫描数据。
     *
     * @param requestJson UTF-8 编码的多源统计请求 JSON。
     * @return 解析后的 [AppDataStatsAggregateResult]。
     */
    fun aggregateAppDataStats(requestJson: String): AppDataStatsAggregateResult =
        AppDataStatsAggregateResult(ok = false, error = "未实现原生应用统计引擎")
}

/**
 * 单个应用经 Rust 引擎聚合后的存储体积条目。
 *
 * @property appKey 应用唯一键（格式 `"$userId:$packageName"`）。
 * @property appBytes 系统统计的应用本体大小（APK + OAT/ODEX，字节）。
 * @property dataBytes 应用总数据大小（含缓存，与系统设置「存储占用」数据口径一致，字节）。
 * @property cacheBytes 应用缓存大小（字节）。
 * @property netDataBytes 扣除缓存后的净用户数据大小（字节）。
 * @property source 数据来源标识（`storage_stats_manager` / `diskstats_cache` / `du_scoped_fallback` / `rust_fs_walk`）。
 */
data class AppDataStatItem(
    val appKey: String,
    val appBytes: Long = 0L,
    val dataBytes: Long = 0L,
    val cacheBytes: Long = 0L,
    val netDataBytes: Long = 0L,
    val source: String = ""
)

/**
 * Rust 应用数据统计聚合接口的结构化结果。
 *
 * @property ok 统计聚合是否成功执行。
 * @property elapsedMs Rust 侧解析与聚合耗时（毫秒）。
 * @property totalApps 成功产出体积数据的应用总数。
 * @property storageStatsHits 命中实时 `StorageStatsManager` 内核配额的应用数量。
 * @property diskstatsCacheHits 命中 `/data/system/diskstats_cache.json` 系统缓存的应用数量。
 * @property duFallbackHits 命中定点分身 `du -sk` 兜底解析的应用数量。
 * @property rustWalkHits 命中 Rust 多线程目录遍历兜底的应用数量。
 * @property diskstatsQueryTime 系统 `diskstats_cache.json` 快照时间戳（毫秒），未知时为 `null`。
 * @property items 以 `appKey` 为键的统计条目映射表。
 * @property error 失败时的可读错误描述。
 */
data class AppDataStatsAggregateResult(
    val ok: Boolean,
    val elapsedMs: Long = 0L,
    val totalApps: Int = 0,
    val storageStatsHits: Int = 0,
    val diskstatsCacheHits: Int = 0,
    val duFallbackHits: Int = 0,
    val rustWalkHits: Int = 0,
    val diskstatsQueryTime: Long? = null,
    val items: Map<String, AppDataStatItem> = emptyMap(),
    val error: String? = null
)

/**
 * Rust JNI 返回 JSON 的解析工具集，负责将底层返回串安全映射为强类型结果对象。
 */
object RustJsonResultParser {

    /**
     * 解析 `nativeCreateBackup` 返回的 JSON 字符串。
     *
     * @param rawJson Rust 层返回的原始 JSON 文本。
     * @return 解析后的 [NativeCreateBackupResult]。
     */
    fun parseCreateBackup(rawJson: String): NativeCreateBackupResult {
        return try {
            val json = JSONObject(rawJson)
            NativeCreateBackupResult(
                ok = json.optBoolean("ok", false),
                cancelled = json.optBoolean("cancelled", false),
                archivePath = json.optString("archivePath", ""),
                archiveSize = json.optLong("archiveSize", 0L),
                blake3 = json.optString("blake3", ""),
                encrypted = json.optBoolean("encrypted", false),
                filesCount = json.optInt("filesCount", 0),
                elapsedMs = json.optLong("elapsedMs", 0L),
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            NativeCreateBackupResult(ok = false, error = "解析打包结果 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeCreateIncrementalBackup` 返回的 JSON 字符串。
     *
     * @param rawJson 原始 JSON 文本。
     * @return 解析后的 [IncrementalBackupResult]。
     */
    fun parseIncrementalBackup(rawJson: String): IncrementalBackupResult {
        return try {
            val json = JSONObject(rawJson)
            IncrementalBackupResult(
                ok = json.optBoolean("ok", false),
                cancelled = json.optBoolean("cancelled", false),
                archivePath = json.optString("archivePath", ""),
                archiveSize = json.optLong("archiveSize", 0L),
                blake3 = json.optString("blake3", ""),
                encrypted = json.optBoolean("encrypted", false),
                filesCount = json.optInt("filesCount", 0),
                skippedFiles = json.optInt("skippedFiles", 0),
                totalScannedFiles = json.optInt("totalScannedFiles", 0),
                savedBytes = json.optLong("savedBytes", 0L),
                elapsedMs = json.optLong("elapsedMs", 0L),
                avgSpeedBytesPerSec = json.optLong("avgSpeedBytesPerSec", 0L),
                isIncremental = json.optBoolean("isIncremental", false),
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            IncrementalBackupResult(ok = false, error = "解析增量打包结果 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeRestoreIncrementalChain` 返回的 JSON 字符串。
     *
     * @param rawJson 原始 JSON 文本。
     * @return 解析后的 [IncrementalRestoreResult]。
     */
    fun parseIncrementalRestore(rawJson: String): IncrementalRestoreResult {
        return try {
            val json = JSONObject(rawJson)
            IncrementalRestoreResult(
                ok = json.optBoolean("ok", false),
                cancelled = json.optBoolean("cancelled", false),
                filesRestored = json.optInt("filesRestored", 0),
                bytesRestored = json.optLong("bytesRestored", 0L),
                deletedApplied = json.optInt("deletedApplied", 0),
                manifestJson = json.optNullableString("manifestJson"),
                elapsedMs = json.optLong("elapsedMs", 0L),
                avgSpeedBytesPerSec = json.optLong("avgSpeedBytesPerSec", 0L),
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            IncrementalRestoreResult(ok = false, error = "解析增量链还原 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeVerifyArchive` 返回的 JSON 字符串。
     *
     * @param rawJson Rust 层返回的原始 JSON 文本。
     * @return 解析后的 [NativeVerifyArchiveResult]。
     */
    fun parseVerifyArchive(rawJson: String): NativeVerifyArchiveResult {
        return try {
            val json = JSONObject(rawJson)
            NativeVerifyArchiveResult(
                ok = json.optBoolean("ok", false),
                valid = json.optBoolean("valid", false),
                actualBlake3 = json.optString("actualBlake3", ""),
                manifestJson = json.optNullableString("manifestJson"),
                encrypted = json.optBoolean("encrypted", false),
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            NativeVerifyArchiveResult(ok = false, valid = false, error = "解析校验结果 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeRestoreBackup` 返回的 JSON 字符串。
     *
     * @param rawJson Rust 层返回的原始 JSON 文本。
     * @return 解析后的 [NativeRestoreBackupResult]。
     */
    fun parseRestoreBackup(rawJson: String): NativeRestoreBackupResult {
        return try {
            val json = JSONObject(rawJson)
            NativeRestoreBackupResult(
                ok = json.optBoolean("ok", false),
                cancelled = json.optBoolean("cancelled", false),
                filesRestored = json.optInt("filesRestored", 0),
                bytesRestored = json.optLong("bytesRestored", 0L),
                manifestJson = json.optNullableString("manifestJson"),
                elapsedMs = json.optLong("elapsedMs", 0L),
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            NativeRestoreBackupResult(ok = false, error = "解析还原结果 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeFtpTestConnection` 返回的 JSON 字符串。
     *
     * @param rawJson 原始 JSON 文本。
     * @return 解析后的 [FtpTestResult]。
     */
    fun parseFtpTest(rawJson: String): FtpTestResult {
        return try {
            val json = JSONObject(rawJson)
            FtpTestResult(
                ok = json.optBoolean("ok", false),
                latencyMs = json.optLong("latencyMs", 0L),
                serverBanner = json.optString("serverBanner", ""),
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            FtpTestResult(ok = false, error = "解析 FTP 测试结果 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeFtpUpload` / `nativeFtpDownload` / `nativeLanSendFile` 返回的传输统计 JSON。
     *
     * @param rawJson 原始 JSON 文本。
     * @return 解析后的 [TransferStatsResult]。
     */
    fun parseTransferStats(rawJson: String): TransferStatsResult {
        return try {
            val json = JSONObject(rawJson)
            TransferStatsResult(
                ok = json.optBoolean("ok", false),
                cancelled = json.optBoolean("cancelled", false),
                bytesTransferred = json.optLong("bytesTransferred", 0L),
                elapsedMs = json.optLong("elapsedMs", 0L),
                avgSpeedBytesPerSec = json.optLong("avgSpeedBytesPerSec", 0L),
                blake3 = json.optString("blake3", ""),
                remotePath = json.optString("remotePath", ""),
                peerAck = json.optBoolean("peerAck", false),
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            TransferStatsResult(ok = false, error = "解析传输统计 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeLanReceiveOnce` 返回的 JSON 字符串。
     *
     * @param rawJson 原始 JSON 文本。
     * @return 解析后的 [LanReceiveResult]。
     */
    fun parseLanReceive(rawJson: String): LanReceiveResult {
        return try {
            val json = JSONObject(rawJson)
            LanReceiveResult(
                ok = json.optBoolean("ok", false),
                cancelled = json.optBoolean("cancelled", false),
                boundPort = json.optInt("boundPort", 0),
                savedFilePath = json.optString("savedFilePath", ""),
                fileName = json.optString("fileName", ""),
                bytesTransferred = json.optLong("bytesTransferred", 0L),
                elapsedMs = json.optLong("elapsedMs", 0L),
                avgSpeedBytesPerSec = json.optLong("avgSpeedBytesPerSec", 0L),
                blake3 = json.optString("blake3", ""),
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            LanReceiveResult(ok = false, error = "解析局域网接收结果 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeLanDiscoverUdp` 返回的局域网设备列表 JSON。
     *
     * @param rawJson 原始 JSON 文本。
     * @return 已发现的 [LanPeer] 列表。
     */
    fun parseLanDiscoverUdp(rawJson: String): List<LanPeer> {
        return try {
            val json = JSONObject(rawJson)
            val peersArray = json.optJSONArray("peers") ?: return emptyList()
            buildList(peersArray.length()) {
                for (i in 0 until peersArray.length()) {
                    val item = peersArray.optJSONObject(i) ?: continue
                    val host = item.optString("host", "").trim()
                    val port = item.optInt("tcpPort", 0)
                    if (host.isNotBlank() && port > 0) {
                        add(
                            LanPeer(
                                deviceName = item.optString("deviceName", host).ifBlank { host },
                                host = host,
                                port = port,
                                source = "UDP",
                                directConnectSupported = item.optBoolean("directPair", false)
                            )
                        )
                    }
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * 解析 `nativeRunBenchmarkSuite` 返回的 4 套件性能压测 JSON 报告。
     *
     * @param rawJson 原始 JSON 文本。
     * @return 解析后的 [BenchmarkSuiteReport]。
     */
    fun parseBenchmarkReport(rawJson: String): BenchmarkSuiteReport {
        return try {
            val json = JSONObject(rawJson)
            val resultsArray = json.optJSONArray("results")
            val entries = buildList {
                if (resultsArray != null) {
                    for (i in 0 until resultsArray.length()) {
                        val obj = resultsArray.optJSONObject(i) ?: continue
                        add(
                            BenchmarkEntry(
                                suite = obj.optString("suite", ""),
                                workload = obj.optString("workload", ""),
                                filesCount = obj.optInt("filesCount", 0),
                                totalBytes = obj.optLong("totalBytes", 0L),
                                outputBytes = obj.optLong("outputBytes", 0L),
                                elapsedMs = obj.optLong("elapsedMs", 0L),
                                throughputMBps = obj.optDouble("throughputMBps", 0.0),
                                compressionRatio = obj.optDouble("compressionRatio", 1.0),
                                skippedFiles = obj.optInt("skippedFiles", 0),
                                blake3Verified = obj.optBoolean("blake3Verified", false)
                            )
                        )
                    }
                }
            }
            BenchmarkSuiteReport(
                ok = json.optBoolean("ok", false),
                scale = json.optString("scale", "quick"),
                totalElapsedMs = json.optLong("totalElapsedMs", 0L),
                results = entries,
                rawJson = rawJson,
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            BenchmarkSuiteReport(
                ok = false,
                rawJson = rawJson,
                error = "解析性能压测报告 JSON 失败: ${e.message}"
            )
        }
    }

    /**
     * 在当前线程解析 JNI 或 CLI 的快照结果，兼容缺少摘要的旧版本，格式错误返回失败对象。
     *
     * @param rawJson 原始 JSON 文本。
     * @return 解析后的 [CdcSnapshotResult]。
     */
    fun parseCdcSnapshot(rawJson: String): CdcSnapshotResult {
        return try {
            val json = JSONObject(rawJson)
            CdcSnapshotResult(
                ok = json.optBoolean("ok", false),
                cancelled = json.optBoolean("cancelled", false),
                snapshotPath = json.optString("snapshotPath", ""),
                snapshotId = json.optString("snapshotId", ""),
                snapshotBlake3 = json.optString("snapshotBlake3", ""),
                totalLogicalBytes = json.optLong("totalLogicalBytes", 0L),
                newChunkBytes = json.optLong("newChunkBytes", 0L),
                dedupSavedBytes = json.optLong("dedupSavedBytes", 0L),
                reusedChunks = json.optInt("reusedChunks", 0),
                newChunks = json.optInt("newChunks", 0),
                elapsedMs = json.optLong("elapsedMs", 0L),
                avgSpeedBytesPerSec = json.optLong("avgSpeedBytesPerSec", 0L),
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            CdcSnapshotResult(ok = false, error = "解析去重快照 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeCdcPruneVault` 返回的 JSON 字符串。
     *
     * @param rawJson 原始 JSON 文本。
     * @return 解析后的 [CdcPruneResult]。
     */
    fun parseCdcPrune(rawJson: String): CdcPruneResult {
        return try {
            val json = JSONObject(rawJson)
            CdcPruneResult(
                ok = json.optBoolean("ok", false),
                deletedChunks = json.optInt("deletedChunks", 0),
                reclaimedBytes = json.optLong("reclaimedBytes", 0L),
                remainingChunks = json.optInt("remainingChunks", 0),
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            CdcPruneResult(ok = false, error = "解析去重仓清理 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeArchiveListEntries` 返回的归档内部条目 JSON。
     *
     * @param rawJson 原始 JSON 文本。
     * @return 解析后的 [ArchiveListEntriesResult]。
     */
    fun parseArchiveListEntries(rawJson: String): ArchiveListEntriesResult {
        return try {
            val json = JSONObject(rawJson)
            val arr = json.optJSONArray("entries")
            val entries = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val path = item.optString("path", "")
                        if (path.isNotBlank()) {
                            add(
                                ArchiveFileEntry(
                                    path = path,
                                    size = item.optLong("size", 0L),
                                    isDir = item.optBoolean("isDir", false)
                                )
                            )
                        }
                    }
                }
            }
            ArchiveListEntriesResult(
                ok = json.optBoolean("ok", false),
                entries = entries,
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            ArchiveListEntriesResult(ok = false, error = "解析归档目录 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeArchiveExtractFile` 返回的单文件提取 JSON。
     *
     * @param rawJson 原始 JSON 文本。
     * @return 解析后的 [ExtractFileResult]。
     */
    fun parseExtractFile(rawJson: String): ExtractFileResult {
        return try {
            val json = JSONObject(rawJson)
            ExtractFileResult(
                ok = json.optBoolean("ok", false),
                outputPath = json.optString("outputPath", ""),
                bytesExtracted = json.optLong("bytesExtracted", 0L),
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            ExtractFileResult(ok = false, error = "解析单文件提取 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeCloudTestConnection` 返回的连接测试 JSON。
     *
     * @param rawJson 原始 JSON 文本。
     * @return 解析后的 [CloudTestResult]。
     */
    fun parseCloudTest(rawJson: String): CloudTestResult {
        return try {
            val json = JSONObject(rawJson)
            // 优先映射 Rust serde 输出的 serverInfo，缺失或为空时兼容旧字段 serverBanner。
            val serverBanner = json.optNullableString("serverInfo")
                ?: json.optString("serverBanner", "")
            CloudTestResult(
                ok = json.optBoolean("ok", false),
                latencyMs = json.optLong("latencyMs", 0L),
                serverBanner = serverBanner,
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            CloudTestResult(ok = false, error = "解析远程连接测试 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeCloudUpload` / `nativeCloudDownload` 返回的远程传输结果 JSON。
     *
     * @param rawJson 原始 JSON 文本。
     * @return 解析后的 [CloudTransferResult]。
     */
    fun parseCloudTransfer(rawJson: String): CloudTransferResult {
        return try {
            val json = JSONObject(rawJson)
            // 优先映射 Rust serde 输出的 resumedFromBytes，缺失时兼容旧字段 resumedFromOffset。
            val resumedOffset = if (json.has("resumedFromBytes") && !json.isNull("resumedFromBytes")) {
                json.optLong("resumedFromBytes", 0L)
            } else {
                json.optLong("resumedFromOffset", 0L)
            }
            CloudTransferResult(
                ok = json.optBoolean("ok", false),
                cancelled = json.optBoolean("cancelled", false),
                bytesTransferred = json.optLong("bytesTransferred", 0L),
                resumedFromOffset = resumedOffset,
                elapsedMs = json.optLong("elapsedMs", 0L),
                avgSpeedBytesPerSec = json.optLong("avgSpeedBytesPerSec", 0L),
                blake3 = json.optString("blake3", ""),
                error = json.optNullableString("error")
            )
        } catch (e: JSONException) {
            CloudTransferResult(ok = false, error = "解析远程传输结果 JSON 失败: ${e.message}")
        }
    }

    /**
     * 解析 `nativeAggregateAppDataStats` 返回的 UTF-8 JSON 字符串。
     *
     * @param rawJson Rust 层返回的原始 JSON 文本。
     * @return 解析后的 [AppDataStatsAggregateResult]。
     */
    fun parseAppDataStatsAggregate(rawJson: String): AppDataStatsAggregateResult {
        return try {
            val obj = JSONObject(rawJson)
            val arr = obj.optJSONArray("items")
            val items = HashMap<String, AppDataStatItem>(arr?.length() ?: 0)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val itemObj = arr.optJSONObject(i) ?: continue
                    val key = itemObj.optString("app_key", "")
                    if (key.isEmpty()) continue
                    items[key] = AppDataStatItem(
                        appKey = key,
                        appBytes = itemObj.optLong("app_bytes", 0L).coerceAtLeast(0L),
                        dataBytes = itemObj.optLong("data_bytes", 0L).coerceAtLeast(0L),
                        cacheBytes = itemObj.optLong("cache_bytes", 0L).coerceAtLeast(0L),
                        netDataBytes = itemObj.optLong("net_data_bytes", 0L).coerceAtLeast(0L),
                        source = itemObj.optString("source", "")
                    )
                }
            }
            val queryTime = if (obj.has("diskstats_query_time") && !obj.isNull("diskstats_query_time")) {
                obj.optLong("diskstats_query_time")
            } else {
                null
            }
            AppDataStatsAggregateResult(
                ok = obj.optBoolean("ok", false),
                elapsedMs = obj.optLong("elapsed_ms", 0L),
                totalApps = obj.optInt("total_apps", items.size),
                storageStatsHits = obj.optInt("storage_stats_hits", 0),
                diskstatsCacheHits = obj.optInt("diskstats_cache_hits", 0),
                duFallbackHits = obj.optInt("du_fallback_hits", 0),
                rustWalkHits = obj.optInt("rust_walk_hits", 0),
                diskstatsQueryTime = queryTime,
                items = items,
                error = obj.optNullableString("error")
            )
        } catch (e: JSONException) {
            AppDataStatsAggregateResult(
                ok = false,
                error = "解析应用统计结果 JSON 失败: ${e.message}"
            )
        }
    }

    /**
     * 安全读取可空字符串字段，规避 `org.json` 在字段为 `JSONObject.NULL` 时返回 `"null"` 字面量的问题。
     *
     * @param key 目标字段键名。
     * @return 字段字符串值；当键缺失、为 `null` 或空串时返回 `null`。
     */
    private fun JSONObject.optNullableString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = optString(key, "")
        return value.takeIf { it.isNotEmpty() }
    }
}

/**
 * 基于 [RustBackupBridge] 的默认原生引擎适配器实现。
 *
 * 在所有 26 个 JNI 调用边界均设置异常保护，确保未加载原生库或底层抛错时不会导致宿主进程崩溃。
 */
class DefaultRustNativeEngine : BackupNativeEngine {

    override fun engineVersion(): String {
        if (!RustBackupBridge.isNativeLoaded) {
            return "原生引擎未加载 (${RustBackupBridge.loadError ?: "unknown"})"
        }
        return try {
            RustBackupBridge.nativeVersion()
        } catch (t: Throwable) {
            "原生引擎不可用 (${t.message ?: t.javaClass.simpleName})"
        }
    }

    override fun createBackup(
        manifestJson: String,
        sourcePaths: List<String>,
        archiveEntries: List<String>,
        outputPath: String,
        compressionLevel: Int,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): NativeCreateBackupResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return NativeCreateBackupResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeCreateBackup(
                manifestJson = manifestJson,
                sourcePaths = sourcePaths.toTypedArray(),
                archiveEntries = archiveEntries.toTypedArray(),
                outputPath = outputPath,
                compressionLevel = compressionLevel,
                passphrase = passphrase?.takeIf { it.isNotEmpty() },
                cancelFlagPath = cancelFlagPath,
                callback = callback
            )
            RustJsonResultParser.parseCreateBackup(raw)
        } catch (t: Throwable) {
            NativeCreateBackupResult(ok = false, error = "调用原生打包失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun createIncrementalBackup(
        manifestJson: String,
        sourcePaths: List<String>,
        archiveEntries: List<String>,
        baseIndexPath: String?,
        outputPath: String,
        indexOutputPath: String,
        compressionLevel: Int,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): IncrementalBackupResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return IncrementalBackupResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeCreateIncrementalBackup(
                manifestJson = manifestJson,
                sourcePaths = sourcePaths.toTypedArray(),
                archiveEntries = archiveEntries.toTypedArray(),
                baseIndexPath = baseIndexPath?.takeIf { it.isNotEmpty() },
                outputPath = outputPath,
                indexOutputPath = indexOutputPath,
                compressionLevel = compressionLevel,
                passphrase = passphrase?.takeIf { it.isNotEmpty() },
                cancelFlagPath = cancelFlagPath,
                callback = callback
            )
            RustJsonResultParser.parseIncrementalBackup(raw)
        } catch (t: Throwable) {
            IncrementalBackupResult(ok = false, error = "调用增量打包失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun verifyArchive(
        archivePath: String,
        expectedBlake3: String?,
        passphrase: String?
    ): NativeVerifyArchiveResult = verifyArchive(archivePath, expectedBlake3, passphrase, null)

    override fun verifyArchive(
        archivePath: String,
        expectedBlake3: String?,
        passphrase: String?,
        callback: BackupProgressCallback?
    ): NativeVerifyArchiveResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return NativeVerifyArchiveResult(ok = false, valid = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = if (callback == null) {
                RustBackupBridge.nativeVerifyArchive(
                    archivePath = archivePath,
                    expectedBlake3 = expectedBlake3?.takeIf { it.isNotEmpty() },
                    passphrase = passphrase?.takeIf { it.isNotEmpty() }
                )
            } else {
                RustBackupBridge.nativeVerifyArchiveWithProgress(
                    archivePath = archivePath,
                    expectedBlake3 = expectedBlake3?.takeIf { it.isNotEmpty() },
                    passphrase = passphrase?.takeIf { it.isNotEmpty() },
                    callback = callback
                )
            }
            RustJsonResultParser.parseVerifyArchive(raw)
        } catch (t: Throwable) {
            NativeVerifyArchiveResult(ok = false, valid = false, error = "调用原生校验失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun restoreBackup(
        archivePath: String,
        targetDir: String,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): NativeRestoreBackupResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return NativeRestoreBackupResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeRestoreBackup(
                archivePath = archivePath,
                targetDir = targetDir,
                passphrase = passphrase?.takeIf { it.isNotEmpty() },
                cancelFlagPath = cancelFlagPath,
                callback = callback
            )
            RustJsonResultParser.parseRestoreBackup(raw)
        } catch (t: Throwable) {
            NativeRestoreBackupResult(ok = false, error = "调用原生解包失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun restoreIncrementalChain(
        chainArchivePaths: List<String>,
        targetDir: String,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): IncrementalRestoreResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return IncrementalRestoreResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeRestoreIncrementalChain(
                chainArchivePaths = chainArchivePaths.toTypedArray(),
                targetDir = targetDir,
                passphrase = passphrase?.takeIf { it.isNotEmpty() },
                cancelFlagPath = cancelFlagPath,
                callback = callback
            )
            RustJsonResultParser.parseIncrementalRestore(raw)
        } catch (t: Throwable) {
            IncrementalRestoreResult(ok = false, error = "调用增量链还原失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun ftpTestConnection(
        host: String,
        port: Int,
        username: String,
        password: String,
        remoteDir: String
    ): FtpTestResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return FtpTestResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeFtpTestConnection(host, port, username, password, remoteDir)
            RustJsonResultParser.parseFtpTest(raw)
        } catch (t: Throwable) {
            FtpTestResult(ok = false, error = "调用 FTP 测试失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun ftpUpload(
        host: String,
        port: Int,
        username: String,
        password: String,
        remoteDir: String,
        localFilePath: String,
        remoteFileName: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): TransferStatsResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return TransferStatsResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeFtpUpload(
                host, port, username, password, remoteDir,
                localFilePath, remoteFileName, cancelFlagPath, callback
            )
            RustJsonResultParser.parseTransferStats(raw)
        } catch (t: Throwable) {
            TransferStatsResult(ok = false, error = "调用 FTP 上传失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun ftpDownload(
        host: String,
        port: Int,
        username: String,
        password: String,
        remoteDir: String,
        remoteFileName: String,
        localOutputPath: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): TransferStatsResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return TransferStatsResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeFtpDownload(
                host, port, username, password, remoteDir,
                remoteFileName, localOutputPath, cancelFlagPath, callback
            )
            RustJsonResultParser.parseTransferStats(raw)
        } catch (t: Throwable) {
            TransferStatsResult(ok = false, error = "调用 FTP 下载失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun lanSendFile(
        host: String,
        port: Int,
        pairingCode: String,
        localFilePath: String,
        displayFileName: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): TransferStatsResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return TransferStatsResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeLanSendFile(
                host, port, pairingCode, localFilePath, displayFileName, cancelFlagPath, callback
            )
            RustJsonResultParser.parseTransferStats(raw)
        } catch (t: Throwable) {
            TransferStatsResult(ok = false, error = "调用局域网发送失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun lanReceiveOnce(
        bindPort: Int,
        pairingCode: String,
        saveDir: String,
        timeoutMs: Long,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): LanReceiveResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return LanReceiveResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeLanReceiveOnce(
                bindPort, pairingCode, saveDir, timeoutMs, cancelFlagPath, callback
            )
            RustJsonResultParser.parseLanReceive(raw)
        } catch (t: Throwable) {
            LanReceiveResult(ok = false, error = "调用局域网接收失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun lanDiscoverUdp(timeoutMs: Long): List<LanPeer> {
        if (!RustBackupBridge.isNativeLoaded) return emptyList()
        return try {
            RustJsonResultParser.parseLanDiscoverUdp(RustBackupBridge.nativeLanDiscoverUdp(timeoutMs))
        } catch (_: Throwable) {
            emptyList()
        }
    }

    override fun lanBroadcastBeacon(
        deviceName: String,
        tcpPort: Int,
        durationMs: Long,
        cancelFlagPath: String
    ): Boolean {
        if (!RustBackupBridge.isNativeLoaded) return false
        return try {
            val raw = RustBackupBridge.nativeLanBroadcastBeacon(deviceName, tcpPort, durationMs, cancelFlagPath)
            JSONObject(raw).optBoolean("ok", false)
        } catch (_: Throwable) {
            false
        }
    }

    override fun runBenchmarkSuite(
        workDir: String,
        suite: String,
        workload: String,
        scale: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): BenchmarkSuiteReport {
        if (!RustBackupBridge.isNativeLoaded) {
            return BenchmarkSuiteReport(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeRunBenchmarkSuite(
                workDir, suite, workload, scale, cancelFlagPath, callback
            )
            RustJsonResultParser.parseBenchmarkReport(raw)
        } catch (t: Throwable) {
            BenchmarkSuiteReport(ok = false, error = "调用性能压测失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun cdcCreateSnapshot(
        vaultDir: String,
        manifestJson: String,
        sourcePaths: List<String>,
        archiveEntries: List<String>,
        compressionLevel: Int,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): CdcSnapshotResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return CdcSnapshotResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeCdcCreateSnapshot(
                vaultDir, manifestJson, sourcePaths.toTypedArray(), archiveEntries.toTypedArray(),
                compressionLevel, cancelFlagPath, callback
            )
            RustJsonResultParser.parseCdcSnapshot(raw)
        } catch (t: Throwable) {
            CdcSnapshotResult(ok = false, error = "创建去重快照失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun cdcRestoreSnapshot(
        vaultDir: String,
        snapshotPath: String,
        targetDir: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): NativeRestoreBackupResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return NativeRestoreBackupResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeCdcRestoreSnapshot(
                vaultDir, snapshotPath, targetDir, cancelFlagPath, callback
            )
            RustJsonResultParser.parseRestoreBackup(raw)
        } catch (t: Throwable) {
            NativeRestoreBackupResult(ok = false, error = "去重快照还原失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun cdcPruneVault(
        vaultDir: String,
        keepSnapshotPaths: List<String>
    ): CdcPruneResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return CdcPruneResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeCdcPruneVault(vaultDir, keepSnapshotPaths.toTypedArray())
            RustJsonResultParser.parseCdcPrune(raw)
        } catch (t: Throwable) {
            CdcPruneResult(ok = false, error = "清理去重仓失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun archiveListEntries(
        archivePath: String,
        passphrase: String?
    ): ArchiveListEntriesResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return ArchiveListEntriesResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeArchiveListEntries(
                archivePath, passphrase?.takeIf { it.isNotEmpty() }
            )
            RustJsonResultParser.parseArchiveListEntries(raw)
        } catch (t: Throwable) {
            ArchiveListEntriesResult(ok = false, error = "读取归档内容失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    override fun archiveExtractFile(
        archivePath: String,
        entryPath: String,
        outputPath: String,
        passphrase: String?
    ): ExtractFileResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return ExtractFileResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeArchiveExtractFile(
                archivePath, entryPath, outputPath, passphrase?.takeIf { it.isNotEmpty() }
            )
            RustJsonResultParser.parseExtractFile(raw)
        } catch (t: Throwable) {
            ExtractFileResult(ok = false, error = "提取文件失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * 用于处理 WebDAV HTTPS/TLS 请求的系统标准 TLS 客户端（避免 Rust 侧引入 OpenSSL 或重编 `.so`）。
     */
    private val webDavTlsClient = WebDavTlsClient()

    /**
     * 判断当前远程请求是否需要交由 Android/JVM 标准 TLS 栈的 WebDAV 客户端处理。
     */
    private fun shouldUseWebDavTlsClient(protocol: String, host: String, useTls: Boolean): Boolean =
        protocol.equals("webdav", ignoreCase = true) && (useTls || WebDavEndpoint.hasHttpsScheme(host))

    override fun cloudTestConnection(
        protocol: String,
        host: String,
        port: Int,
        username: String,
        password: String,
        remotePath: String,
        useTls: Boolean
    ): CloudTestResult {
        if (shouldUseWebDavTlsClient(protocol, host, useTls)) {
            return webDavTlsClient.testConnection(host, port, username, password, remotePath, true)
        }
        val (normHost, normPort, normPath) = normalizePlainWebDavArgs(protocol, host, port, remotePath)
        if (!RustBackupBridge.isNativeLoaded) {
            return CloudTestResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeCloudTestConnection(
                protocol, normHost, normPort, username, password, normPath, useTls
            )
            RustJsonResultParser.parseCloudTest(raw)
        } catch (t: Throwable) {
            CloudTestResult(ok = false, error = "测试远程连接失败: ${WebDavTlsErrorFormatter.sanitize(t.message ?: t.javaClass.simpleName)}")
        }
    }

    override fun cloudUpload(
        protocol: String,
        host: String,
        port: Int,
        username: String,
        password: String,
        remotePath: String,
        useTls: Boolean,
        localFilePath: String,
        remoteFileName: String,
        resumeStatePath: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): CloudTransferResult {
        if (shouldUseWebDavTlsClient(protocol, host, useTls)) {
            return webDavTlsClient.upload(
                host = host,
                port = port,
                username = username,
                password = password,
                remotePath = remotePath,
                useTls = true,
                localFilePath = localFilePath,
                remoteFileName = remoteFileName,
                resumeStatePath = resumeStatePath,
                cancelFlagPath = cancelFlagPath,
                callback = callback
            )
        }
        val (normHost, normPort, normPath) = normalizePlainWebDavArgs(protocol, host, port, remotePath)
        if (!RustBackupBridge.isNativeLoaded) {
            return CloudTransferResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeCloudUpload(
                protocol, normHost, normPort, username, password, normPath, useTls,
                localFilePath, remoteFileName, resumeStatePath, cancelFlagPath, callback
            )
            RustJsonResultParser.parseCloudTransfer(raw)
        } catch (t: Throwable) {
            CloudTransferResult(ok = false, error = "远程上传失败: ${WebDavTlsErrorFormatter.sanitize(t.message ?: t.javaClass.simpleName)}")
        }
    }

    override fun cloudDownload(
        protocol: String,
        host: String,
        port: Int,
        username: String,
        password: String,
        remotePath: String,
        useTls: Boolean,
        remoteFileName: String,
        localOutputPath: String,
        resumeStatePath: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): CloudTransferResult {
        if (shouldUseWebDavTlsClient(protocol, host, useTls)) {
            return webDavTlsClient.download(
                host = host,
                port = port,
                username = username,
                password = password,
                remotePath = remotePath,
                useTls = true,
                remoteFileName = remoteFileName,
                localOutputPath = localOutputPath,
                resumeStatePath = resumeStatePath,
                cancelFlagPath = cancelFlagPath,
                callback = callback
            )
        }
        val (normHost, normPort, normPath) = normalizePlainWebDavArgs(protocol, host, port, remotePath)
        if (!RustBackupBridge.isNativeLoaded) {
            return CloudTransferResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeCloudDownload(
                protocol, normHost, normPort, username, password, normPath, useTls,
                remoteFileName, localOutputPath, resumeStatePath, cancelFlagPath, callback
            )
            RustJsonResultParser.parseCloudTransfer(raw)
        } catch (t: Throwable) {
            CloudTransferResult(ok = false, error = "远程下载失败: ${WebDavTlsErrorFormatter.sanitize(t.message ?: t.javaClass.simpleName)}")
        }
    }

    /**
     * 当用户填写了完整 `http://` WebDAV URL 时，将其拆解为纯主机、端口与目录后再交给 Rust HTTP 客户端。
     */
    private fun normalizePlainWebDavArgs(
        protocol: String,
        host: String,
        port: Int,
        remotePath: String
    ): Triple<String, Int, String> {
        if (!protocol.equals("webdav", ignoreCase = true) || !WebDavEndpoint.hasHttpScheme(host)) {
            return Triple(host, port, remotePath)
        }
        return runCatching {
            val ep = WebDavEndpoint.parse(host, port, remotePath, useTls = false)
            Triple(ep.host, ep.port, ep.basePath)
        }.getOrDefault(Triple(host, port, remotePath))
    }

    /**
     * 调用 Rust 原生引擎聚合多源应用体积数据，在原生库缺失或发生异常时安全降级返回失败结果。
     *
     * @param requestJson UTF-8 编码的多源统计请求 JSON。
     * @return 解析后的 [AppDataStatsAggregateResult]。
     */
    override fun aggregateAppDataStats(requestJson: String): AppDataStatsAggregateResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return AppDataStatsAggregateResult(ok = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeAggregateAppDataStats(requestJson)
            RustJsonResultParser.parseAppDataStatsAggregate(raw)
        } catch (t: Throwable) {
            AppDataStatsAggregateResult(
                ok = false,
                error = "应用数据统计聚合失败: ${t.message ?: t.javaClass.simpleName}"
            )
        }
    }

    /**
     * 构造原生库未加载时的统一降级错误说明。
     *
     * @return 错误描述字符串。
     */
    private fun nativeUnavailableMessage(): String =
        "Rust 原生引擎未加载: ${RustBackupBridge.loadError ?: "缺少 .so 动态库"}"
}
