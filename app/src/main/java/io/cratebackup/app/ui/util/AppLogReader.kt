package io.cratebackup.app.ui.util

import android.content.Context
import android.net.Uri
import android.os.Process
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 读取当前应用进程可访问的近期 Android 日志，供设置页诊断使用。
 *
 * 读取过程限定在当前 PID、设置子进程超时与行数/单行长度上限，并在取消时销毁子进程。
 */
internal object AppLogReader {
    /** Android 系统日志读取命令的绝对路径。 */
    private const val COMMAND = "/system/bin/logcat"

    /** 最多返回的非敏感日志行数。 */
    private const val MAX_LINES = 160

    /** 单行日志允许保留的最大字符数，防止异常大日志占用过多 UI 内存。 */
    private const val MAX_LINE_CHARS = 2048

    /** `logcat -d` 子进程最长等待时间（秒）。 */
    private const val PROCESS_TIMEOUT_SECONDS = 10L

    /**
     * 在 I/O 调度器读取当前应用进程的有限日志行，并过滤包含敏感字段名称的内容。
     *
     * 通过当前进程 PID 限定读取范围，避免混入其他进程记录；读取失败或超时时返回空列表，
     * 取消异常继续向上传播，且绝不输出任何日志内容或异常详情。
     *
     * @return 按系统输出顺序排列的近期非敏感日志行，最多返回 [MAX_LINES] 行。
     */
    suspend fun readRecentLogs(): List<String> = withContext(Dispatchers.IO) {
        val activeContext = coroutineContext
        var process: java.lang.Process? = null
        try {
            process = ProcessBuilder(
                COMMAND,
                "-d",
                "-t",
                MAX_LINES.toString(),
                "-v",
                "time",
                "--pid=${Process.myPid()}"
            )
                .redirectErrorStream(true)
                .start()
            val ring = ArrayDeque<String>(MAX_LINES)
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                while (true) {
                    activeContext.ensureActive()
                    val line = reader.readLine() ?: break
                    if (containsSensitiveFieldName(line)) continue
                    val bounded = if (line.length > MAX_LINE_CHARS) {
                        line.take(MAX_LINE_CHARS) + "…"
                    } else {
                        line
                    }
                    if (ring.size >= MAX_LINES) ring.removeFirst()
                    ring.addLast(bounded)
                }
            }
            val finished = process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
            }
            ring.toList()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        } finally {
            process?.destroyForcibly()
        }
    }

    /**
     * 通过系统文档选择器返回的 URI 将近期日志写为 UTF-8 TXT 文本。
     *
     * 文件流仅在 I/O 调度器内打开并由 `use` 关闭。目标不可写、流无法创建或写入失败时返回 `false`，
     * 不输出异常详情或日志正文，避免把潜在敏感内容写入系统日志；取消异常继续传播。
     *
     * @param context 用于访问内容解析器的应用上下文。
     * @param uri 用户通过系统保存对话框选择的目标 URI。
     * @param lines 已读取并经过敏感字段名称过滤的日志行。
     * @return 文本完整写入目标文档时返回 `true`，其他情况返回 `false`。
     */
    suspend fun exportLogs(context: Context, uri: Uri, lines: List<String>): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val content = lines.joinToString(separator = "\n", postfix = "\n")
                val output = context.contentResolver.openOutputStream(uri, "wt")
                    ?: return@withContext false
                output.use { stream ->
                    stream.write(content.toByteArray(StandardCharsets.UTF_8))
                }
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }

    /**
     * 判断一行日志是否含有明显的凭据字段名称，避免设置页再次展示此类内容。
     *
     * @param line 待检查的原始日志行。
     * @return 行内出现密码、令牌或密钥字段名称时返回 `true`。
     */
    private fun containsSensitiveFieldName(line: String): Boolean {
        val normalized = line.lowercase(Locale.ROOT)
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
