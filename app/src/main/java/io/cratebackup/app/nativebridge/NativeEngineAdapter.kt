package io.cratebackup.app.nativebridge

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
}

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
                                source = "UDP"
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
 * 在所有 14 个 JNI 调用边界均设置异常保护，确保未加载原生库或底层抛错时不会导致宿主进程崩溃。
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
    ): NativeVerifyArchiveResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return NativeVerifyArchiveResult(ok = false, valid = false, error = nativeUnavailableMessage())
        }
        return try {
            val raw = RustBackupBridge.nativeVerifyArchive(
                archivePath = archivePath,
                expectedBlake3 = expectedBlake3?.takeIf { it.isNotEmpty() },
                passphrase = passphrase?.takeIf { it.isNotEmpty() }
            )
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

    /**
     * 构造原生库未加载时的统一降级错误说明。
     *
     * @return 错误描述字符串。
     */
    private fun nativeUnavailableMessage(): String =
        "Rust 原生引擎未加载: ${RustBackupBridge.loadError ?: "缺少 .so 动态库"}"
}
