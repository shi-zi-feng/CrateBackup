package io.cratebackup.app.ui.util

import android.content.Context
import android.net.Uri
import android.os.Process
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets

/**
 * 读取当前应用进程可访问的近期 Android 日志，供设置页诊断使用。
 *
 * @property COMMAND Android 系统日志读取命令的绝对路径。
 */
internal object AppLogReader {
    private const val COMMAND = "/system/bin/logcat"

    /**
     * 在 I/O 调度器读取当前应用进程的有限日志行，并过滤包含敏感字段名称的内容。
     *
     * 通过当前进程 PID 限定读取范围，避免混入本应用其他进程或系统组件的记录。读取失败或命令不可用时返回空列表，
     * 不影响设置页面生命周期，也不记录任何日志内容或异常详情。
     *
     * @return 按系统输出顺序排列的近期非敏感日志行，最多返回 160 行。
     */
    suspend fun readRecentLogs(): List<String> = withContext(Dispatchers.IO) {
        runCatching {
            val process = ProcessBuilder(
                COMMAND,
                "-d",
                "-t",
                "160",
                "-v",
                "time",
                "--pid=${Process.myPid()}"
            )
                .redirectErrorStream(true)
                .start()
            val lines = process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                reader.readLines()
            }
            process.waitFor()
            lines.filterNot(::containsSensitiveFieldName).takeLast(160)
        }.getOrDefault(emptyList())
    }

    /**
     * 通过系统文档选择器返回的 URI 将近期日志写为 UTF-8 TXT 文本。
     *
     * 文件流仅在 I/O 调度器内打开并由 `use` 关闭。目标不可写、流无法创建或写入失败时返回 `false`，
     * 不输出异常详情或日志正文，避免把潜在敏感内容写入系统日志。
     *
     * @param context 用于访问内容解析器的应用上下文。
     * @param uri 用户通过系统保存对话框选择的目标 URI。
     * @param lines 已读取并经过敏感字段名称过滤的日志行。
     * @return 文本完整写入目标文档时返回 `true`，其他情况返回 `false`。
     */
    suspend fun exportLogs(context: Context, uri: Uri, lines: List<String>): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val content = lines.joinToString(separator = "\n", postfix = "\n")
                val output = context.contentResolver.openOutputStream(uri, "wt")
                    ?: return@runCatching false
                output.use { stream ->
                    stream.write(content.toByteArray(StandardCharsets.UTF_8))
                }
                true
            }.getOrDefault(false)
        }

    /**
     * 判断一行日志是否含有明显的凭据字段名称，避免设置页再次展示此类内容。
     *
     * @param line 待检查的原始日志行。
     * @return 行内出现密码、令牌或密钥字段名称时返回 `true`。
     */
    private fun containsSensitiveFieldName(line: String): Boolean {
        val normalized = line.lowercase()
        return SENSITIVE_FIELD_MARKERS.any(normalized::contains)
    }

    /** 需要从设置页日志视图中剔除的凭据字段名称。 */
    private val SENSITIVE_FIELD_MARKERS = listOf(
        "password",
        "passphrase",
        "token",
        "secret",
        "口令",
        "密码",
        "令牌",
        "密钥"
    )
}
