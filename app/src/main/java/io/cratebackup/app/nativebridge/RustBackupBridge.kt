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
}
