package io.cratebackup.app.nativebridge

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
 * 原生备份引擎抽象接口，用于在业务管道中解耦 JNI 调用并支持 JVM 单元测试替身。
 */
interface BackupNativeEngine {

    /**
     * 获取引擎版本信息；若原生库不可用则返回可读的降级说明。
     *
     * @return 引擎版本字符串。
     */
    fun engineVersion(): String

    /**
     * 执行归档打包。
     *
     * @param manifestJson UTF-8 清单 JSON。
     * @param sourcePaths 源路径列表。
     * @param archiveEntries 归档内相对路径列表。
     * @param outputPath 输出归档路径。
     * @param compressionLevel Zstandard 压缩等级。
     * @param passphrase 可选加密口令。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 进度回调。
     * @return 结构化打包结果。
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
     * 执行归档校验。
     *
     * @param archivePath 归档路径。
     * @param expectedBlake3 预期 BLAKE3 摘要。
     * @param passphrase 可选解密口令。
     * @return 结构化校验结果。
     */
    fun verifyArchive(
        archivePath: String,
        expectedBlake3: String?,
        passphrase: String?
    ): NativeVerifyArchiveResult

    /**
     * 执行归档解包还原。
     *
     * @param archivePath 归档路径。
     * @param targetDir 目标目录路径。
     * @param passphrase 可选解密口令。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 进度回调。
     * @return 结构化还原结果。
     */
    fun restoreBackup(
        archivePath: String,
        targetDir: String,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): NativeRestoreBackupResult
}

/**
 * Rust JNI 返回 JSON 的解析工具集，负责将底层返回串安全映射为强类型结果对象。
 */
object RustJsonResultParser {

    /**
     * 解析 `nativeCreateBackup` 返回的 JSON 字符串。
     *
     * @param rawJson Rust 层返回的原始 JSON 文本。
     * @return 解析后的 [NativeCreateBackupResult]；若 JSON 格式异常则返回失败结果。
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
            NativeCreateBackupResult(
                ok = false,
                error = "解析打包结果 JSON 失败: ${e.message}"
            )
        }
    }

    /**
     * 解析 `nativeVerifyArchive` 返回的 JSON 字符串。
     *
     * @param rawJson Rust 层返回的原始 JSON 文本。
     * @return 解析后的 [NativeVerifyArchiveResult]；若 JSON 格式异常则返回校验失败。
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
            NativeVerifyArchiveResult(
                ok = false,
                valid = false,
                error = "解析校验结果 JSON 失败: ${e.message}"
            )
        }
    }

    /**
     * 解析 `nativeRestoreBackup` 返回的 JSON 字符串。
     *
     * @param rawJson Rust 层返回的原始 JSON 文本。
     * @return 解析后的 [NativeRestoreBackupResult]；若 JSON 格式异常则返回失败结果。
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
            NativeRestoreBackupResult(
                ok = false,
                error = "解析还原结果 JSON 失败: ${e.message}"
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
 * 在所有 JNI 调用边界均设置异常保护，确保未加载原生库或底层抛错时不会导致宿主进程崩溃。
 */
class DefaultRustNativeEngine : BackupNativeEngine {

    /**
     * 获取 Rust 原生引擎版本信息；若原生库未加载则返回降级状态提示。
     *
     * @return 版本号或未加载说明。
     */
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

    /**
     * 委托 [RustBackupBridge.nativeCreateBackup] 执行归档打包并解析 JSON 响应。
     *
     * @param manifestJson UTF-8 清单 JSON。
     * @param sourcePaths 源路径列表。
     * @param archiveEntries 归档内相对路径列表。
     * @param outputPath 输出归档路径。
     * @param compressionLevel Zstandard 压缩等级。
     * @param passphrase 可选加密口令。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 进度回调。
     * @return 结构化打包结果。
     */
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
            return NativeCreateBackupResult(
                ok = false,
                error = "Rust 原生引擎未加载: ${RustBackupBridge.loadError ?: "缺少 .so 动态库"}"
            )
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
            NativeCreateBackupResult(
                ok = false,
                error = "调用原生打包失败: ${t.message ?: t.javaClass.simpleName}"
            )
        }
    }

    /**
     * 委托 [RustBackupBridge.nativeVerifyArchive] 执行归档校验并解析 JSON 响应。
     *
     * @param archivePath 归档路径。
     * @param expectedBlake3 预期 BLAKE3 摘要。
     * @param passphrase 可选解密口令。
     * @return 结构化校验结果。
     */
    override fun verifyArchive(
        archivePath: String,
        expectedBlake3: String?,
        passphrase: String?
    ): NativeVerifyArchiveResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return NativeVerifyArchiveResult(
                ok = false,
                valid = false,
                error = "Rust 原生引擎未加载: ${RustBackupBridge.loadError ?: "缺少 .so 动态库"}"
            )
        }
        return try {
            val raw = RustBackupBridge.nativeVerifyArchive(
                archivePath = archivePath,
                expectedBlake3 = expectedBlake3?.takeIf { it.isNotEmpty() },
                passphrase = passphrase?.takeIf { it.isNotEmpty() }
            )
            RustJsonResultParser.parseVerifyArchive(raw)
        } catch (t: Throwable) {
            NativeVerifyArchiveResult(
                ok = false,
                valid = false,
                error = "调用原生校验失败: ${t.message ?: t.javaClass.simpleName}"
            )
        }
    }

    /**
     * 委托 [RustBackupBridge.nativeRestoreBackup] 执行归档解包还原并解析 JSON 响应。
     *
     * @param archivePath 归档路径。
     * @param targetDir 目标目录路径。
     * @param passphrase 可选解密口令。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 进度回调。
     * @return 结构化还原结果。
     */
    override fun restoreBackup(
        archivePath: String,
        targetDir: String,
        passphrase: String?,
        cancelFlagPath: String,
        callback: BackupProgressCallback
    ): NativeRestoreBackupResult {
        if (!RustBackupBridge.isNativeLoaded) {
            return NativeRestoreBackupResult(
                ok = false,
                error = "Rust 原生引擎未加载: ${RustBackupBridge.loadError ?: "缺少 .so 动态库"}"
            )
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
            NativeRestoreBackupResult(
                ok = false,
                error = "调用原生解包失败: ${t.message ?: t.javaClass.simpleName}"
            )
        }
    }
}
