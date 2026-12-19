package io.cratebackup.app.nativebridge

/**
 * Rust 核心引擎（`libcratebackup_core.so`）的 JNI 静态桥接入口。
 *
 * 该对象在类初始化阶段安全加载原生动态库；在 JVM 单元测试环境或缺失 ABI 动态库时不会崩溃，
 * 而是将 [isNativeLoaded] 置为 `false` 并在 [loadError] 中保留诊断信息，便于上层优雅降级。
 * 所有原生方法均遵循 JSON 返回契约且禁止向日志输出加密口令。
 */
object RustBackupBridge {

    /**
     * 原生共享库 `cratebackup_core` 是否已成功加载。
     */
    val isNativeLoaded: Boolean

    /**
     * 当原生库加载失败时记录的简要错误原因；加载成功时为 `null`。
     */
    val loadError: String?

    init {
        var loaded = false
        var error: String? = null
        try {
            System.loadLibrary("cratebackup_core")
            loaded = true
        } catch (t: UnsatisfiedLinkError) {
            error = t.message ?: "无法加载原生库 cratebackup_core"
        } catch (t: SecurityException) {
            error = t.message ?: "加载原生库被安全策略拒绝"
        }
        isNativeLoaded = loaded
        loadError = error
    }

    /**
     * 查询 Rust 原生引擎版本号与启用的算法能力描述。
     *
     * @return 版本标识字符串，例如 `cratebackup-core 0.1.0 (zstd+blake3+chacha20poly1305)`。
     */
    @JvmStatic
    external fun nativeVersion(): String

    /**
     * 调用 Rust 原生统计引擎聚合多源应用体积数据（`StorageStatsManager`、`diskstats_cache.json`、
     * 定点分身 `du` 与非 Root 多线程目录遍历），返回结构化 UTF-8 JSON 结果串。
     *
     * @param requestJson UTF-8 编码的多源统计请求 JSON。
     * @return Rust 返回的 UTF-8 JSON 聚合结果串。
     */
    @JvmStatic
    external fun nativeAggregateAppDataStats(requestJson: String): String

    /**
     * 调用 Rust 引擎创建单个应用的压缩/加密归档包。
     *
     * 底层采用临时文件写入 + 原子重命名策略，并周期性轮询 [cancelFlagPath] 以支持中途取消。
     *
     * @param manifestJson UTF-8 编码的归档清单 JSON 内容，将作为 `manifest.json` 写入包内。
     * @param sourcePaths 宿主机待打包的文件或目录绝对路径数组。
     * @param archiveEntries 与 [sourcePaths] 一一对应的归档内部相对路径数组。
     * @param outputPath 最终输出归档文件路径。
     * @param compressionLevel Zstandard 压缩等级（1..19）。
     * @param passphrase 可选加密口令；为 `null` 或空串时创建明文归档，严禁打印到日志。
     * @param cancelFlagPath 取消标志文件路径；当该文件出现时底层会中止打包并清理临时文件。
     * @param callback 分片与字节进度回调对象。
     * @return Rust 返回的 UTF-8 JSON 结果串。
     */
    @JvmStatic
    external fun nativeCreateBackup(
        manifestJson: String,
        sourcePaths: Array<String>,
        archiveEntries: Array<String>,
        outputPath: String,
        compressionLevel: Int,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): String

    /**
     * 调用 Rust 引擎校验归档文件的 BLAKE3 完整性（以及可选加密校验）。
     *
     * @param archivePath 待校验的归档文件绝对路径。
     * @param expectedBlake3 期望的十六进制 BLAKE3 摘要；为 `null` 时仅计算并验证包内结构。
     * @param passphrase 若归档已加密则传入解密口令；严禁输出到日志。
     * @return Rust 返回的 UTF-8 JSON 校验结果串。
     */
    @JvmStatic
    external fun nativeVerifyArchive(
        archivePath: String,
        expectedBlake3: String?,
        passphrase: String?
    ): String

    /** 带真实归档读取字节进度的多核完整性校验。 */
    @JvmStatic
    external fun nativeVerifyArchiveWithProgress(
        archivePath: String,
        expectedBlake3: String?,
        passphrase: String?,
        callback: BackupProgressCallback
    ): String

    /**
     * 调用 Rust 引擎将归档文件解包还原至目标目录。
     *
     * @param archivePath 待还原的归档文件绝对路径。
     * @param targetDir 解包输出的目标目录路径。
     * @param passphrase 若归档已加密则传入解密口令；严禁输出到日志。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 解包进度回调对象。
     * @return Rust 返回的 UTF-8 JSON 还原结果串。
     */
    @JvmStatic
    external fun nativeRestoreBackup(
        archivePath: String,
        targetDir: String,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): String

    /**
     * 调用 Rust 引擎创建基于 BLAKE3 文件指纹的增量备份归档。
     *
     * 对比 [baseIndexPath] 中记录的基线文件索引，仅打包新增或变更文件，同时写出更新后的索引文件 [indexOutputPath]。
     *
     * @param manifestJson UTF-8 清单 JSON。
     * @param sourcePaths 源文件路径数组。
     * @param archiveEntries 与源路径一一对应的归档相对路径数组。
     * @param baseIndexPath 上一次备份的索引 JSON 路径；为空时自动执行全量基线打包并生成索引。
     * @param outputPath 输出 `.cbak` 归档路径。
     * @param indexOutputPath 更新后的文件指纹索引输出路径。
     * @param compressionLevel Zstandard 压缩等级（1..19）。
     * @param passphrase 可选加密口令（严禁输出到日志）。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 实时分片与字节进度回调。
     * @return Rust 返回的 UTF-8 JSON 结果串。
     */
    @JvmStatic
    external fun nativeCreateIncrementalBackup(
        manifestJson: String,
        sourcePaths: Array<String>,
        archiveEntries: Array<String>,
        baseIndexPath: String?,
        outputPath: String,
        indexOutputPath: String,
        compressionLevel: Int,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): String

    /**
     * 调用 Rust 引擎按序还原完整增量归档链（`[base.cbak, inc1.cbak, ...]`）并应用删除清单。
     *
     * @param chainArchivePaths 按从基线到目标有序排列的归档路径数组。
     * @param targetDir 解包输出目标目录。
     * @param passphrase 可选解密口令（严禁输出到日志）。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 实时还原进度回调。
     * @return Rust 返回的 UTF-8 JSON 结果串。
     */
    @JvmStatic
    external fun nativeRestoreIncrementalChain(
        chainArchivePaths: Array<String>,
        targetDir: String,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): String

    /**
     * 通过纯 Rust RFC 959 被动模式 FTP 客户端测试远程服务器连接与登录可用性。
     *
     * @param host FTP 服务器主机地址。
     * @param port FTP 端口（默认 21）。
     * @param username 登录用户名。
     * @param password 登录密码（严禁记录日志）。
     * @param remoteDir 远程目标目录。
     * @return Rust 返回的 UTF-8 JSON 测试结果串。
     */
    @JvmStatic
    external fun nativeFtpTestConnection(
        host: String,
        port: Int,
        username: String,
        password: String,
        remoteDir: String
    ): String

    /**
     * 通过纯 Rust 高速被动模式 FTP 客户端上传本地归档文件并实时回调吞吐速率与 BLAKE3。
     *
     * @param host FTP 服务器主机地址。
     * @param port FTP 端口。
     * @param username 登录用户名。
     * @param password 登录密码（严禁记录日志）。
     * @param remoteDir 远程目录路径（不存在时自动尝试创建）。
     * @param localFilePath 本地待上传文件绝对路径。
     * @param remoteFileName 远程保存文件名。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 上传进度与速率回调。
     * @return Rust 返回的 UTF-8 JSON 传输统计结果串。
     */
    @JvmStatic
    external fun nativeFtpUpload(
        host: String,
        port: Int,
        username: String,
        password: String,
        remoteDir: String,
        localFilePath: String,
        remoteFileName: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): String

    /**
     * 通过纯 Rust 高速被动模式 FTP 客户端以 `.tmp` 原子方式下载远程归档并校验 BLAKE3。
     *
     * @param host FTP 服务器主机地址。
     * @param port FTP 端口。
     * @param username 登录用户名。
     * @param password 登录密码（严禁记录日志）。
     * @param remoteDir 远程目录路径。
     * @param remoteFileName 远程文件名。
     * @param localOutputPath 本地最终输出文件路径。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 下载进度与速率回调。
     * @return Rust 返回的 UTF-8 JSON 传输统计结果串。
     */
    @JvmStatic
    external fun nativeFtpDownload(
        host: String,
        port: Int,
        username: String,
        password: String,
        remoteDir: String,
        remoteFileName: String,
        localOutputPath: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): String

    /**
     * 通过纯 Rust `CBL1` 局域网 P2P 高速协议向目标接收端发送文件（含挑战配对码验证与 BLAKE3 确认）。
     *
     * @param host 接收端局域网 IP。
     * @param port 接收端监听 TCP 端口。
     * @param pairingCode 6 位配对码（严禁输出到日志）。
     * @param localFilePath 本地待发送文件路径。
     * @param displayFileName 展示给接收端的文件名。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 发送进度与速率回调。
     * @return Rust 返回的 UTF-8 JSON 发送统计结果串。
     */
    @JvmStatic
    external fun nativeLanSendFile(
        host: String,
        port: Int,
        pairingCode: String,
        localFilePath: String,
        displayFileName: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): String

    /**
     * 启动纯 Rust `CBL1` 局域网 P2P 接收端监听一次传输，校验配对码与 BLAKE3 后原子落盘。
     *
     * @param bindPort 本地监听端口（0 表示由系统分配）。
     * @param pairingCode 期望的配对码。
     * @param saveDir 接收文件保存目录。
     * @param timeoutMs 等待连接超时毫秒数。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 接收进度与速率回调。
     * @return Rust 返回的 UTF-8 JSON 接收结果串。
     */
    @JvmStatic
    external fun nativeLanReceiveOnce(
        bindPort: Int,
        pairingCode: String,
        saveDir: String,
        timeoutMs: Long,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): String

    /**
     * 在 UDP 45871 端口执行局域网设备主动广播发现。
     *
     * @param timeoutMs 监听发现响应的超时时间（毫秒）。
     * @return Rust 返回的 UTF-8 JSON 设备列表结果串。
     */
    @JvmStatic
    external fun nativeLanDiscoverUdp(timeoutMs: Long): String

    /**
     * 在 UDP 45871 端口周期性广播本机接收端信标，便于局域网内其他设备免手动输入 IP 自动发现。
     *
     * @param deviceName 本机设备展示名。
     * @param tcpPort 本机 `CBL1` 接收端监听端口。
     * @param durationMs 最大广播持续时间（毫秒）。
     * @param cancelFlagPath 取消标志文件路径。
     * @return Rust 返回的 UTF-8 JSON 状态串。
     */
    @JvmStatic
    external fun nativeLanBroadcastBeacon(
        deviceName: String,
        tcpPort: Int,
        durationMs: Long,
        cancelFlagPath: String
    ): String

    /**
     * 执行纯 Rust 合成数据集 4 套件性能压测（本地全量 / 增量 / 环回 FTP / 环回局域网）。
     *
     * @param workDir 压测临时工作目录（结束后底层自动清理全部合成文件）。
     * @param suite 压测套件：`local_full`、`incremental`、`ftp`、`lan` 或 `all`。
     * @param workload 负载模型：`small_files`、`large_files`、`mixed` 或 `all`。
     * @param scale 数据规模：`quick` 或 `standard`。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 压测进度回调。
     * @return Rust 返回的 UTF-8 JSON 压测报告串。
     */
    @JvmStatic
    external fun nativeRunBenchmarkSuite(
        workDir: String,
        suite: String,
        workload: String,
        scale: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): String

    /**
     * 调用 Rust FastCDC 块级去重仓创建应用快照，跨版本与跨应用自动复用相同数据块。
     *
     * @param vaultDir 去重仓根目录（包含 `chunks/` 与 `snapshots/`）。
     * @param manifestJson UTF-8 清单 JSON。
     * @param sourcePaths 源文件路径数组。
     * @param archiveEntries 归档相对路径数组。
     * @param compressionLevel Zstandard 压缩等级。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 进度回调。
     * @return Rust 返回的 UTF-8 JSON 快照结果串。
     */
    @JvmStatic
    external fun nativeCdcCreateSnapshot(
        vaultDir: String,
        manifestJson: String,
        sourcePaths: Array<String>,
        archiveEntries: Array<String>,
        compressionLevel: Int,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): String

    /**
     * 从 Rust FastCDC 去重仓按快照清单重组并还原应用文件至目标目录。
     *
     * @param vaultDir 去重仓根目录。
     * @param snapshotPath 快照 JSON 文件路径。
     * @param targetDir 还原输出目标目录。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 进度回调。
     * @return Rust 返回的 UTF-8 JSON 还原结果串。
     */
    @JvmStatic
    external fun nativeCdcRestoreSnapshot(
        vaultDir: String,
        snapshotPath: String,
        targetDir: String,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): String

    /**
     * 清理 Rust FastCDC 去重仓中不再被任何保留快照引用的孤立数据块以回收存储空间。
     *
     * @param vaultDir 去重仓根目录。
     * @param keepSnapshotPaths 需要保留的快照 JSON 路径数组。
     * @return Rust 返回的 UTF-8 JSON 回收统计串。
     */
    @JvmStatic
    external fun nativeCdcPruneVault(
        vaultDir: String,
        keepSnapshotPaths: Array<String>
    ): String

    /**
     * 列出 `.cbak` 归档或 CDC 快照内部的所有目录与文件条目（不向磁盘解包数据载荷）。
     *
     * @param archivePath `.cbak` 归档路径或 CDC 快照 `.json` 路径。
     * @param passphrase 若为加密 `.cbak` 则传入解密口令（严禁日志输出）。
     * @return Rust 返回的 UTF-8 JSON 条目列表串。
     */
    @JvmStatic
    external fun nativeArchiveListEntries(
        archivePath: String,
        passphrase: String?
    ): String

    /**
     * 从 `.cbak` 归档或 CDC 快照中按原子方式单独提取指定内部文件至本地路径。
     *
     * @param archivePath `.cbak` 归档路径或 CDC 快照 `.json` 路径。
     * @param entryPath 归档内部目标文件相对路径。
     * @param outputPath 本地提取输出绝对路径。
     * @param passphrase 若为加密 `.cbak` 则传入解密口令（严禁日志输出）。
     * @return Rust 返回的 UTF-8 JSON 提取结果串。
     */
    @JvmStatic
    external fun nativeArchiveExtractFile(
        archivePath: String,
        entryPath: String,
        outputPath: String,
        passphrase: String?
    ): String

    /**
     * 通过纯 Rust 客户端测试 WebDAV / SFTP / SMB 远程存储服务器的连通性与认证。
     *
     * @param protocol 协议标识：`webdav`、`sftp` 或 `smb`。
     * @param host 服务器地址。
     * @param port 端口。
     * @param username 用户名。
     * @param password 密码（严禁记录日志）。
     * @param remotePath 远程目录或共享路径。
     * @param useTls 是否启用 TLS/HTTPS。
     * @return Rust 返回的 UTF-8 JSON 连接测试结果串。
     */
    @JvmStatic
    external fun nativeCloudTestConnection(
        protocol: String,
        host: String,
        port: Int,
        username: String,
        password: String,
        remotePath: String,
        useTls: Boolean
    ): String

    /**
     * 通过纯 Rust 客户端上传本地归档至 WebDAV / SFTP / SMB，支持 `.resume.json` 断点续传。
     *
     * @param protocol 协议标识：`webdav`、`sftp` 或 `smb`。
     * @param host 服务器地址。
     * @param port 端口。
     * @param username 用户名。
     * @param password 密码（严禁记录日志）。
     * @param remotePath 远程目录或共享路径。
     * @param useTls 是否启用 TLS/HTTPS。
     * @param localFilePath 本地待上传文件路径。
     * @param remoteFileName 远程保存文件名。
     * @param resumeStatePath 断点续传检查点 `.resume.json` 路径。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 上传进度与速率回调。
     * @return Rust 返回的 UTF-8 JSON 上传结果串。
     */
    @JvmStatic
    external fun nativeCloudUpload(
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
    ): String

    /**
     * 通过纯 Rust 客户端从 WebDAV / SFTP / SMB 下载远程归档，支持 `.resume.json` 断点续传。
     *
     * @param protocol 协议标识：`webdav`、`sftp` 或 `smb`。
     * @param host 服务器地址。
     * @param port 端口。
     * @param username 用户名。
     * @param password 密码（严禁记录日志）。
     * @param remotePath 远程目录或共享路径。
     * @param useTls 是否启用 TLS/HTTPS。
     * @param remoteFileName 远程文件名。
     * @param localOutputPath 本地最终输出文件路径。
     * @param resumeStatePath 断点续传检查点 `.resume.json` 路径。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 下载进度与速率回调。
     * @return Rust 返回的 UTF-8 JSON 下载结果串。
     */
    @JvmStatic
    external fun nativeCloudDownload(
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
    ): String

    /**
     * 调用 Rust 原生流式摘要引擎按 256 KiB 分块计算文件摘要，支持协作式取消。
     *
     * @param filePath 待校验本地文件绝对路径。
     * @param algorithm 摘要算法标识（`blake3`、`sha1`、`md5` 或 `sha256`）。
     * @param cancelFlagPath 可选取消标志文件路径。
     * @return Rust 返回的 UTF-8 JSON 结果串（包含 `ok`、`digest`、`bytesRead`、`cancelled`、`error`）。
     */
    @JvmStatic
    external fun nativeDigestFile(
        filePath: String,
        algorithm: String,
        cancelFlagPath: String
    ): String

    /**
     * 调用 Rust 原生笔记编解码模块执行 HTML 转义、复选框解析、OPPO HTML 校验排序、
     * vivo 占位标记安全剥离以及目标品牌富文本格式编码。
     *
     * @param requestJson UTF-8 编码的转换请求 JSON。
     * @return Rust 返回的 UTF-8 JSON 转换结果串。
     */
    @JvmStatic
    external fun nativeTransformNotePayload(requestJson: String): String
}
