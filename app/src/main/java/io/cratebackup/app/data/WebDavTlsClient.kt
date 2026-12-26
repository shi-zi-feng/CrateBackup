package io.cratebackup.app.data

import io.cratebackup.app.nativebridge.BackupProgressCallback
import io.cratebackup.app.nativebridge.CloudTestResult
import io.cratebackup.app.nativebridge.CloudTransferResult
import io.cratebackup.app.nativebridge.RustBackupBridge
import org.json.JSONObject
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.io.StringReader
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.cert.CertPathValidatorException
import java.util.Base64
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 规范化后的 WebDAV 连接端点描述。
 *
 * @property useTls 是否使用 HTTPS/TLS 加密连接。
 * @property host 纯主机名或 IP 地址（不包含协议头、端口与路径；IPv6 字面量不含方括号）。
 * @property port 实际生效的服务端口（1..65535）。
 * @property basePath 规范化后的基础目录路径（以 `/` 开头，除根目录外不以 `/` 结尾）。
 */
data class WebDavEndpoint(
    val useTls: Boolean,
    val host: String,
    val port: Int,
    val basePath: String
) {
    /**
     * 当前端点对应的协议方案（`https` 或 `http`）。
     */
    val scheme: String
        get() = if (useTls) "https" else "http"

    /**
     * 用于 URL 与 `Host` 请求头拼接的主机文本（IPv6 自动补全方括号）。
     */
    private val hostForUrl: String
        get() = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host

    /**
     * 构造目录级请求地址（末尾保留 `/` 以兼容多数 WebDAV 服务端）。
     *
     * @return 完整的目录 URL 字符串。
     */
    fun buildDirectoryUrl(): String {
        val encoded = encodePath(basePath)
        val suffix = if (encoded.endsWith("/")) encoded else "$encoded/"
        return "$scheme://$hostForUrl:$port$suffix"
    }

    /**
     * 构造指定子目录前缀的请求地址（供逐级 `MKCOL` 使用）。
     *
     * @param normalizedPrefix 规范化后的目录路径（例如 `/CrateBackup/sub`）。
     * @return 完整的子目录 URL 字符串。
     */
    fun buildDirectoryUrl(normalizedPrefix: String): String {
        val encoded = encodePath(normalizedPrefix)
        val suffix = if (encoded.endsWith("/")) encoded else "$encoded/"
        return "$scheme://$hostForUrl:$port$suffix"
    }

    /**
     * 构造指定远端文件的完整请求 URL，并拦截路径穿越字符。
     *
     * @param fileName 目标文件名（不得包含 `/`、`\` 或 `..`）。
     * @return 完整的文件 URL 字符串。
     * @throws IllegalArgumentException 当文件名非法或包含路径穿越片段时抛出。
     */
    fun buildFileUrl(fileName: String): String {
        val fullPath = joinRemotePath(basePath, fileName)
        return "$scheme://$hostForUrl:$port${encodePath(fullPath)}"
    }

    /**
     * 计算相对于 `Host` 头的完整路径与文件名（供断点续传标识与返回展示使用）。
     *
     * @param fileName 目标文件名。
     * @return 规范化后的远端绝对路径。
     * @throws IllegalArgumentException 当文件名非法时抛出。
     */
    fun fullRemotePath(fileName: String): String = joinRemotePath(basePath, fileName)

    /**
     * 返回 `Host` 请求头值（默认端口省略端口号以兼容严格反向代理）。
     *
     * @return HTTP `Host` 请求头内容。
     */
    fun hostHeaderValue(): String {
        val isDefault = (useTls && port == DEFAULT_HTTPS_PORT) || (!useTls && port == DEFAULT_HTTP_PORT)
        return if (isDefault) hostForUrl else "$hostForUrl:$port"
    }

    companion object {
        /** WebDAV HTTPS 默认端口。 */
        const val DEFAULT_HTTPS_PORT = 443

        /** WebDAV HTTP 默认端口。 */
        const val DEFAULT_HTTP_PORT = 80

        /**
         * 判断用户输入的主机字段是否显式携带 `https://` 协议头。
         *
         * @param rawHost 用户输入的原始服务器地址。
         * @return 若去除空白后以 `https://` 开头（忽略大小写）则返回 `true`。
         */
        fun hasHttpsScheme(rawHost: String): Boolean =
            rawHost.trim().startsWith("https://", ignoreCase = true)

        /**
         * 判断用户输入的主机字段是否显式携带 `http://` 协议头。
         *
         * @param rawHost 用户输入的原始服务器地址。
         * @return 若去除空白后以 `http://` 开头（忽略大小写）则返回 `true`。
         */
        fun hasHttpScheme(rawHost: String): Boolean =
            rawHost.trim().startsWith("http://", ignoreCase = true)

        /**
         * 在切换 HTTPS 开关时按需更新默认端口号；用户自定义端口保持不变。
         *
         * @param currentPort 当前输入的端口号。
         * @param enableTls 切换后的 HTTPS 开关状态。
         * @return 建议使用的端口号。
         */
        fun togglePortForTls(currentPort: Int, enableTls: Boolean): Int {
            return when {
                enableTls && (currentPort <= 0 || currentPort == DEFAULT_HTTP_PORT) -> DEFAULT_HTTPS_PORT
                !enableTls && (currentPort <= 0 || currentPort == DEFAULT_HTTPS_PORT) -> DEFAULT_HTTP_PORT
                else -> currentPort
            }
        }

        /**
         * 将用户填写的服务器地址、端口、远程目录与 TLS 开关解析为规范化 [WebDavEndpoint]。
         *
         * 支持以下输入形式：
         * - 纯域名/IP：`dav.example.com`、`192.168.1.2`、`::1`、`[::1]`
         * - 带协议头的完整 URL：`https://dav.example.com:8443/dav`、`http://192.168.1.2:5005/backup`
         *
         * @param rawHost 原始服务器地址或完整 URL。
         * @param rawPort 配置的端口号（`<= 0` 时按协议取默认端口 443/80）。
         * @param rawRemotePath 配置的远程目录路径。
         * @param useTls 开关配置的 TLS 状态；若 `rawHost` 显式携带协议头则以协议头为准。
         * @return 解析后的 [WebDavEndpoint]。
         * @throws IllegalArgumentException 当服务器地址为空、格式非法或包含 URL 内嵌 `userInfo` 时抛出。
         */
        fun parse(
            rawHost: String,
            rawPort: Int,
            rawRemotePath: String,
            useTls: Boolean
        ): WebDavEndpoint {
            val trimmedHost = rawHost.trim()
            if (trimmedHost.isEmpty()) {
                throw IllegalArgumentException("请先填写远程服务器地址")
            }

            // 显式协议头优先，防止用户粘贴 https://... 却因开关状态错配而走错协议。
            val effectiveTls: Boolean
            val parsedHost: String
            val parsedPort: Int
            val urlPath: String

            if (trimmedHost.contains("://")) {
                val uri = try {
                    URI(trimmedHost)
                } catch (_: Exception) {
                    throw IllegalArgumentException("服务器地址格式无效，请检查域名或 URL")
                }
                val scheme = uri.scheme?.lowercase(Locale.ROOT)
                effectiveTls = when (scheme) {
                    "https" -> true
                    "http" -> false
                    else -> throw IllegalArgumentException("WebDAV 仅支持 http:// 或 https:// 协议")
                }
                // 严禁接受 URL 内嵌的 userInfo 或将其透传至错误消息，避免凭据泄露。
                if (uri.rawUserInfo != null) {
                    throw IllegalArgumentException("请勿在服务器地址 URL 中嵌入账号或密码，请改用独立的用户名与密码字段")
                }
                parsedHost = uri.host?.trim('[', ']')?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("服务器地址缺少有效主机名")
                parsedPort = when {
                    uri.port in 1..65535 -> uri.port
                    rawPort in 1..65535 && !isDefaultPortMismatch(rawPort, effectiveTls) -> rawPort
                    effectiveTls -> DEFAULT_HTTPS_PORT
                    else -> DEFAULT_HTTP_PORT
                }
                urlPath = uri.path.orEmpty()
            } else {
                effectiveTls = useTls
                val unwrapped = trimmedHost.trim('[', ']')
                // 若用户输入了形如 example.com:8443 的非 IPv6 地址，拆出主机与端口。
                if (!trimmedHost.startsWith('[') && unwrapped.count { it == ':' } == 1) {
                    val idx = unwrapped.lastIndexOf(':')
                    val h = unwrapped.substring(0, idx).trim()
                    val p = unwrapped.substring(idx + 1).trim().toIntOrNull()
                    if (h.isEmpty() || p == null || p !in 1..65535) {
                        throw IllegalArgumentException("服务器地址或端口格式无效")
                    }
                    parsedHost = h
                    parsedPort = p
                    urlPath = ""
                } else {
                    parsedHost = unwrapped
                    parsedPort = if (rawPort in 1..65535) {
                        rawPort
                    } else if (effectiveTls) {
                        DEFAULT_HTTPS_PORT
                    } else {
                        DEFAULT_HTTP_PORT
                    }
                    urlPath = ""
                }
            }

            val mergedPath = mergeBasePath(urlPath, rawRemotePath)
            return WebDavEndpoint(
                useTls = effectiveTls,
                host = parsedHost,
                port = parsedPort,
                basePath = mergedPath
            )
        }

        /**
         * 判断配置的端口是否是与目标协议相反的默认端口（用于粘贴 URL 时自动修正默认端口）。
         */
        private fun isDefaultPortMismatch(port: Int, effectiveTls: Boolean): Boolean =
            (effectiveTls && port == DEFAULT_HTTP_PORT) || (!effectiveTls && port == DEFAULT_HTTPS_PORT)

        /**
         * 合并 URL 中自带路径与配置的远程目录路径，并做斜杠规范化。
         */
        private fun mergeBasePath(urlPath: String, remotePath: String): String {
            val a = urlPath.replace('\\', '/').trim('/')
            val b = remotePath.trim().replace('\\', '/').trim('/')
            val combined = when {
                a.isEmpty() && b.isEmpty() -> ""
                a.isEmpty() -> b
                b.isEmpty() -> a
                b.equals(a, ignoreCase = false) || b.startsWith("$a/") -> b
                else -> "$a/$b"
            }
            return if (combined.isEmpty()) "/" else "/$combined"
        }

        /**
         * 拼接远端目录与文件名，并按路径分段严格拦截穿越片段与非法控制字符。
         *
         * 仅拒绝独立路径段 `.`、`..`、路径分隔符与 `\u0000`，以兼容 `a..b.cbak` 等合法文件名。
         *
         * @param dir 远端目录路径。
         * @param fileName 目标文件名。
         * @return 规范化后的远端绝对路径。
         * @throws IllegalArgumentException 当目录或文件名包含路径穿越段或非法字符时抛出。
         */
        fun joinRemotePath(dir: String, fileName: String): String {
            val cleanName = fileName.trim()
            if (cleanName.isEmpty()
                || cleanName == "."
                || cleanName == ".."
                || cleanName.contains('/')
                || cleanName.contains('\\')
                || cleanName.contains('\u0000')
            ) {
                throw IllegalArgumentException("远程文件名包含非法路径字符")
            }
            val rawDir = dir.trim().replace('\\', '/')
            if (rawDir.contains('\u0000')) {
                throw IllegalArgumentException("远程目录包含非法路径字符")
            }
            val dirSegments = rawDir.split('/').filter { it.isNotEmpty() }
            if (dirSegments.any { it == "." || it == ".." }) {
                throw IllegalArgumentException("远程目录包含非法路径穿越片段")
            }
            val normDir = dirSegments.joinToString("/")
            return if (normDir.isEmpty()) "/$cleanName" else "/$normDir/$cleanName"
        }

        /**
         * 按路径分段进行 RFC 3986 风格的 UTF-8 编码（空格编码为 `%20` 而非 `+`）。
         *
         * @param path 原始绝对路径。
         * @return 编码后的路径字符串（以 `/` 开头）。
         */
        fun encodePath(path: String): String {
            val segments = path.replace('\\', '/').split('/').filter { it.isNotEmpty() }
            if (segments.isEmpty()) return "/"
            return "/" + segments.joinToString("/") { seg ->
                URLEncoder.encode(seg, Charsets.UTF_8.name()).replace("+", "%20")
            }
        }
    }
}

/**
 * WebDAV 远程目录条目。
 *
 * @property name 条目名称（已解码）。
 * @property path 远端路径。
 * @property isDirectory 是否为目录。
 * @property contentLength 文件大小（字节），目录或未知时为 `null`。
 */
data class WebDavDirectoryEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val contentLength: Long? = null
)

/**
 * WebDAV 列出目录结果。
 *
 * @property ok 是否成功获取目录列表。
 * @property entries 目录与文件条目列表。
 * @property error 失败时的友好脱敏错误说明。
 */
data class WebDavListResult(
    val ok: Boolean,
    val entries: List<WebDavDirectoryEntry> = emptyList(),
    val error: String? = null
)

/**
 * WebDAV HTTPS/TLS 与网络错误格式化器，统一输出脱敏且可读的中文错误提示。
 */
object WebDavTlsErrorFormatter {

    private val basicAuthRegex = Regex("(?i)basic\\s+[A-Za-z0-9+/=]+")
    private val userInfoRegex = Regex("(https?://)[^/@\\s]+@")
    private val bearerRegex = Regex("(?i)bearer\\s+[A-Za-z0-9._\\-]+")

    /**
     * 对异常消息执行脱敏处理，移除可能残留的 `Basic`/`Bearer` 凭据与 URL 内嵌用户信息。
     *
     * @param message 原始异常或错误消息。
     * @return 脱敏后的安全文本。
     */
    fun sanitize(message: String?): String {
        if (message.isNullOrBlank()) return ""
        return message
            .replace(basicAuthRegex, "Basic ***")
            .replace(bearerRegex, "Bearer ***")
            .replace(userInfoRegex, "$1***@")
            .trim()
    }

    /**
     * 将网络或 TLS 异常转换为面向用户的中文错误文案。
     *
     * @param throwable 捕获的异常对象。
     * @return 脱敏后的中文错误描述。
     */
    fun fromThrowable(throwable: Throwable): String {
        return when (throwable) {
            is IllegalArgumentException -> sanitize(throwable.message).ifEmpty { "WebDAV 参数无效" }
            is SSLPeerUnverifiedException -> "HTTPS 证书域名校验失败，请检查服务器地址是否与证书匹配"
            is SSLHandshakeException -> {
                if (hasCause<CertPathValidatorException>(throwable)) {
                    "HTTPS 证书不受信任或已过期，请检查服务器证书链与系统时间"
                } else {
                    "HTTPS/TLS 握手失败，请确认服务端已启用 TLS 且端口正确"
                }
            }
            is SSLException -> "HTTPS 安全连接异常，请检查端口是否为 HTTPS 或证书配置是否正确"
            is UnknownHostException -> "无法解析服务器地址，请检查域名拼写与网络连接"
            is SocketTimeoutException -> "连接或读写超时，请检查服务器是否可达及网络状态"
            is ConnectException -> "无法连接到服务器指定端口，请确认 WebDAV 服务已启动且端口开放"
            else -> {
                val detail = sanitize(throwable.message)
                if (detail.isEmpty()) "WebDAV 请求失败（${throwable.javaClass.simpleName}）"
                else "WebDAV 请求失败：$detail"
            }
        }
    }

    /**
     * 将 HTTP 状态码转换为简洁的中文错误说明。
     *
     * @param action 操作名称（如 `连接`、`上传`、`下载`、`列出目录`）。
     * @param code HTTP 响应状态码。
     * @return 中文错误说明。
     */
    fun fromHttpStatus(action: String, code: Int): String {
        return when (code) {
            401, 403 -> "WebDAV 认证失败（HTTP $code），请检查用户名、密码或应用专用密码"
            404 -> "WebDAV 远程路径或文件不存在（HTTP 404）"
            405 -> "WebDAV 服务端不支持当前操作（HTTP 405）"
            409 -> "WebDAV 目标父目录不存在或路径冲突（HTTP 409）"
            413 -> "上传文件超出服务端限制（HTTP 413）"
            507 -> "WebDAV 远程存储空间不足（HTTP 507）"
            in 500..599 -> "WebDAV 服务端异常（HTTP $code），请稍后重试"
            else -> "WebDAV $action 失败（HTTP $code）"
        }
    }

    /**
     * 沿异常链检查是否包含指定类型原因。
     */
    private inline fun <reified T : Throwable> hasCause(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is T) return true
            cur = cur.cause
        }
        return false
    }
}

/**
 * 基于 Android / JVM 标准 `HttpURLConnection` 与 `HttpsURLConnection` 的 WebDAV 客户端。
 *
 * 设计意图：
 * 1. 直接复用系统 BoringSSL/Conscrypt TLS 1.2/1.3 协议栈与系统 CA 信任库，无需在 Rust 层
 *    引入 OpenSSL/`rustls`/`ring` 等高体积原生依赖或重编三套 ABI `.so`。
 * 2. 完整支持连通性测试（`OPTIONS`）、流式上传（`MKCOL` + `HEAD` + `PUT` + 断点续传）、
 *    流式下载（`HEAD` + `GET` + `Range` 断点续传 + `.tmp` 原子落盘）以及目录列举（`PROPFIND`）。
 * 3. 所有凭据仅用于构造请求头，绝不写入日志或错误文案；所有文件 I/O 显式指定 UTF-8。
 *
 * @property digestFileProvider 可选的文件 BLAKE3 摘要计算器（默认在原生库已加载时调用 Rust 流式摘要引擎）。
 */
class WebDavTlsClient(
    private val connectTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val digestFileProvider: (filePath: String, cancelFlagPath: String) -> String = ::defaultBlake3Digest
) {

    /**
     * 测试 WebDAV 远端连通性与认证状态（发送 `OPTIONS` 请求）。
     *
     * @param host 服务器地址或完整 URL。
     * @param port 端口（`<= 0` 时使用协议默认端口）。
     * @param username 登录用户名。
     * @param password 登录密码（严禁写入日志）。
     * @param remotePath 远程目录路径。
     * @param useTls 是否启用 HTTPS/TLS。
     * @return 结构化测试结果 [CloudTestResult]。
     */
    fun testConnection(
        host: String,
        port: Int,
        username: String,
        password: String,
        remotePath: String,
        useTls: Boolean
    ): CloudTestResult {
        val started = System.nanoTime()
        return try {
            val endpoint = WebDavEndpoint.parse(host, port, remotePath, useTls)
            val conn = openConnection(endpoint.buildDirectoryUrl(), "OPTIONS", username, password)
            try {
                val code = conn.responseCode
                val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
                // 部分 WebDAV 服务（如特定反向代理）对目录 OPTIONS 返回 405 但仍证明可达且鉴权通过。
                if (code in 200..399 || code == 405) {
                    val server = conn.getHeaderField("Server").orEmpty()
                    val dav = conn.getHeaderField("DAV").orEmpty()
                    val banner = listOf(server, if (dav.isNotBlank()) "DAV:$dav" else "")
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                        .ifBlank { "HTTP $code (${endpoint.scheme.uppercase(Locale.ROOT)})" }
                    CloudTestResult(ok = true, latencyMs = elapsedMs, serverBanner = banner)
                } else {
                    CloudTestResult(
                        ok = false,
                        latencyMs = elapsedMs,
                        error = WebDavTlsErrorFormatter.fromHttpStatus("连接", code)
                    )
                }
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            CloudTestResult(ok = false, error = WebDavTlsErrorFormatter.fromThrowable(t))
        }
    }

    /**
     * 将本地文件流式上传至 WebDAV 远端，支持 `HEAD` 探测、`Content-Range` 断点续传与取消标志。
     *
     * @param host 服务器地址或完整 URL。
     * @param port 端口。
     * @param username 登录用户名。
     * @param password 登录密码（严禁写入日志）。
     * @param remotePath 远程目录路径。
     * @param useTls 是否启用 HTTPS/TLS。
     * @param localFilePath 本地待上传文件绝对路径。
     * @param remoteFileName 远端文件名（禁止路径穿越）。
     * @param resumeStatePath 断点续传 `.resume.json` 路径。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 进度与速率回调。
     * @return 上传结果 [CloudTransferResult]。
     */
    fun upload(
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
        val started = System.nanoTime()
        // 在流关闭作用域外记录取消态，防止 FixedLengthOutputStream.close() 抛 IOException 覆盖 cancelled。
        var cancelled = false
        return try {
            if (isCancelled(cancelFlagPath)) {
                return CloudTransferResult(ok = false, cancelled = true, error = "已取消上传")
            }
            val endpoint = WebDavEndpoint.parse(host, port, remotePath, useTls)
            val fullRemote = endpoint.fullRemotePath(remoteFileName)
            val localFile = File(localFilePath)
            if (!localFile.exists() || !localFile.isFile) {
                return CloudTransferResult(ok = false, error = "待上传的本地文件不存在")
            }
            val fileSize = localFile.length()
            val transferId = "webdav:up:${endpoint.host}:$fullRemote"

            // 尽力逐级创建远程目录；已存在或服务不支持 MKCOL 时忽略并交由 PUT 校验。
            ensureDirectories(endpoint, username, password)

            val fileUrl = endpoint.buildFileUrl(remoteFileName)
            var resumeOffset = 0L
            val checkpoint = loadCheckpoint(resumeStatePath)
            if (checkpoint != null &&
                checkpoint.transferId == transferId &&
                checkpoint.fileSize == fileSize &&
                checkpoint.offsetBytes in 1 until fileSize
            ) {
                val remoteSize = headRemoteSize(fileUrl, username, password)
                if (remoteSize != null && remoteSize > 0L) {
                    resumeOffset = minOf(checkpoint.offsetBytes, remoteSize)
                }
            }

            val remaining = (fileSize - resumeOffset).coerceAtLeast(0L)
            val conn = openConnection(fileUrl, "PUT", username, password)
            try {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(remaining)
                if (resumeOffset > 0L && remaining > 0L) {
                    conn.setRequestProperty(
                        "Content-Range",
                        "bytes $resumeOffset-${fileSize - 1}/$fileSize"
                    )
                }

                var offset = resumeOffset
                var sinceCheckpoint = 0L
                val buffer = ByteArray(IO_BUFFER_SIZE)
                var lastEmitTime = started

                RandomAccessFile(localFile, "r").use { raf ->
                    if (resumeOffset > 0L) {
                        raf.seek(resumeOffset)
                    }
                    conn.outputStream.use { out ->
                        while (offset < fileSize) {
                            if (isCancelled(cancelFlagPath)) {
                                cancelled = true
                                saveCheckpoint(
                                    resumeStatePath,
                                    ResumeCheckpointData(transferId, fileSize, offset)
                                )
                                break
                            }
                            val read = raf.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            offset += read
                            sinceCheckpoint += read

                            val now = System.nanoTime()
                            if (offset == fileSize || now - lastEmitTime >= PROGRESS_INTERVAL_NS) {
                                lastEmitTime = now
                                val elapsedSec = ((now - started) / 1_000_000_000.0).coerceAtLeast(0.001)
                                val speed = ((offset - resumeOffset) / elapsedSec).toLong().coerceAtLeast(0L)
                                val chunkIdx = if (fileSize > 0L) ((offset * 64L) / fileSize).toInt().coerceIn(0, 64) else 64
                                callback.onProgress(chunkIdx, 64, offset, fileSize, speed)
                            }
                            if (sinceCheckpoint >= CHECKPOINT_FLUSH_BYTES) {
                                sinceCheckpoint = 0L
                                saveCheckpoint(
                                    resumeStatePath,
                                    ResumeCheckpointData(transferId, fileSize, offset)
                                )
                            }
                        }
                        if (!cancelled) {
                            out.flush()
                        }
                    }
                }
                if (cancelled) {
                    return CloudTransferResult(ok = false, cancelled = true, error = "已取消上传")
                }

                val code = conn.responseCode
                if (code !in 200..299) {
                    return CloudTransferResult(
                        ok = false,
                        error = WebDavTlsErrorFormatter.fromHttpStatus("上传", code)
                    )
                }
            } finally {
                conn.disconnect()
            }

            clearCheckpoint(resumeStatePath)
            val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
            val avgSpeed = (((fileSize - resumeOffset) * 1000L) / elapsedMs).coerceAtLeast(0L)
            val digest = digestFileProvider(localFile.absolutePath, cancelFlagPath)
            CloudTransferResult(
                ok = true,
                bytesTransferred = fileSize,
                resumedFromOffset = resumeOffset,
                elapsedMs = elapsedMs,
                avgSpeedBytesPerSec = avgSpeed,
                blake3 = digest
            )
        } catch (t: Throwable) {
            if (cancelled) {
                CloudTransferResult(ok = false, cancelled = true, error = "已取消上传")
            } else {
                CloudTransferResult(ok = false, error = WebDavTlsErrorFormatter.fromThrowable(t))
            }
        }
    }

    /**
     * 从 WebDAV 远端流式下载文件至本地，支持 `Range` 断点续传与 `.tmp` 原子替换。
     *
     * @param host 服务器地址或完整 URL。
     * @param port 端口。
     * @param username 登录用户名。
     * @param password 登录密码（严禁写入日志）。
     * @param remotePath 远程目录路径。
     * @param useTls 是否启用 HTTPS/TLS。
     * @param remoteFileName 远端文件名（禁止路径穿越）。
     * @param localOutputPath 本地最终输出文件路径。
     * @param resumeStatePath 断点续传 `.resume.json` 路径。
     * @param cancelFlagPath 取消标志文件路径。
     * @param callback 进度与速率回调。
     * @return 下载结果 [CloudTransferResult]。
     */
    fun download(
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
        val started = System.nanoTime()
        // 独立记录取消标志与传输进度，避免关闭流或服务端提前断流时丢失 cancelled 与断点。
        var cancelled = false
        var transferId = ""
        var totalSize = 0L
        var downloadedOffset = 0L
        return try {
            if (localOutputPath.isBlank()) {
                return CloudTransferResult(ok = false, error = "本地输出路径不能为空")
            }
            if (isCancelled(cancelFlagPath)) {
                return CloudTransferResult(ok = false, cancelled = true, error = "已取消下载")
            }
            val endpoint = WebDavEndpoint.parse(host, port, remotePath, useTls)
            val fullRemote = endpoint.fullRemotePath(remoteFileName)
            val fileUrl = endpoint.buildFileUrl(remoteFileName)
            val outFile = File(localOutputPath)
            outFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
            val tmpFile = File("$localOutputPath.tmp")
            transferId = "webdav:down:${endpoint.host}:$fullRemote"

            val remoteTotal = headRemoteSize(fileUrl, username, password) ?: 0L
            var resumeOffset = 0L
            if (tmpFile.exists()) {
                val cp = loadCheckpoint(resumeStatePath)
                if (cp != null &&
                    cp.transferId == transferId &&
                    (remoteTotal == 0L || cp.fileSize == remoteTotal) &&
                    cp.offsetBytes > 0L &&
                    tmpFile.length() >= cp.offsetBytes &&
                    (remoteTotal == 0L || cp.offsetBytes < remoteTotal)
                ) {
                    resumeOffset = cp.offsetBytes
                }
            }

            val conn = openConnection(fileUrl, "GET", username, password)
            downloadedOffset = resumeOffset
            totalSize = remoteTotal
            try {
                if (resumeOffset > 0L) {
                    conn.setRequestProperty("Range", "bytes=$resumeOffset-")
                }
                val code = conn.responseCode
                if (code != 200 && code != 206) {
                    return CloudTransferResult(
                        ok = false,
                        error = WebDavTlsErrorFormatter.fromHttpStatus("下载", code)
                    )
                }
                // 服务端忽略 Range 返回 200 时，安全回退为从头覆盖写入，避免文件尾部拼接损坏。
                if (code == 200) {
                    resumeOffset = 0L
                    downloadedOffset = 0L
                } else {
                    // 校验 HTTP 206 的 Content-Range 起始偏移与总长度，防止错位续传污染本地文件。
                    if (resumeOffset <= 0L) {
                        return CloudTransferResult(
                            ok = false,
                            error = "WebDAV 服务端返回了非预期的分段响应（HTTP 206）"
                        )
                    }
                    val contentRange = parseContentRange(conn.getHeaderField("Content-Range"))
                        ?: return CloudTransferResult(
                            ok = false,
                            error = "WebDAV 服务端返回的 Content-Range 响应头缺失或格式无效"
                        )
                    if (contentRange.first != resumeOffset) {
                        return CloudTransferResult(
                            ok = false,
                            error = "WebDAV 断点续传起始偏移不匹配（期望 $resumeOffset，实际 ${contentRange.first}）"
                        )
                    }
                    val rangeTotal = contentRange.second
                    if (rangeTotal != null && rangeTotal > 0L) {
                        if (remoteTotal > 0L && rangeTotal != remoteTotal) {
                            return CloudTransferResult(
                                ok = false,
                                error = "WebDAV 远程文件大小已变化，请重新下载"
                            )
                        }
                        totalSize = rangeTotal
                    }
                }
                val contentLength = conn.contentLengthLong.takeIf { it > 0L } ?: 0L
                if (code == 200 && contentLength > 0L) {
                    totalSize = contentLength
                } else if (totalSize <= 0L && contentLength > 0L) {
                    totalSize = resumeOffset + contentLength
                }

                val buffer = ByteArray(IO_BUFFER_SIZE)
                var sinceCheckpoint = 0L
                var lastEmitTime = started

                BufferedInputStream(conn.inputStream, IO_BUFFER_SIZE).use { input ->
                    if (resumeOffset > 0L) {
                        RandomAccessFile(tmpFile, "rw").use { raf ->
                            raf.setLength(resumeOffset)
                            raf.seek(resumeOffset)
                            try {
                                while (true) {
                                    if (isCancelled(cancelFlagPath)) {
                                        cancelled = true
                                        saveCheckpoint(
                                            resumeStatePath,
                                            ResumeCheckpointData(transferId, totalSize, downloadedOffset)
                                        )
                                        break
                                    }
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    raf.write(buffer, 0, read)
                                    downloadedOffset += read
                                    sinceCheckpoint += read
                                    val now = System.nanoTime()
                                    if (now - lastEmitTime >= PROGRESS_INTERVAL_NS) {
                                        lastEmitTime = now
                                        emitDownloadProgress(callback, started, downloadedOffset, resumeOffset, totalSize)
                                    }
                                    if (sinceCheckpoint >= CHECKPOINT_FLUSH_BYTES) {
                                        sinceCheckpoint = 0L
                                        saveCheckpoint(
                                            resumeStatePath,
                                            ResumeCheckpointData(transferId, totalSize, downloadedOffset)
                                        )
                                    }
                                }
                            } finally {
                                // 即使 read 抛 Premature EOF 或连接重置，也尽量落盘已写入字节以便续传。
                                if (!cancelled && downloadedOffset > resumeOffset) {
                                    runCatching { raf.fd.sync() }
                                }
                            }
                        }
                    } else {
                        FileOutputStream(tmpFile, false).use { out ->
                            try {
                                while (true) {
                                    if (isCancelled(cancelFlagPath)) {
                                        cancelled = true
                                        saveCheckpoint(
                                            resumeStatePath,
                                            ResumeCheckpointData(transferId, totalSize, downloadedOffset)
                                        )
                                        break
                                    }
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    out.write(buffer, 0, read)
                                    downloadedOffset += read
                                    sinceCheckpoint += read
                                    val now = System.nanoTime()
                                    if (now - lastEmitTime >= PROGRESS_INTERVAL_NS) {
                                        lastEmitTime = now
                                        emitDownloadProgress(callback, started, downloadedOffset, resumeOffset, totalSize)
                                    }
                                    if (sinceCheckpoint >= CHECKPOINT_FLUSH_BYTES) {
                                        sinceCheckpoint = 0L
                                        saveCheckpoint(
                                            resumeStatePath,
                                            ResumeCheckpointData(transferId, totalSize, downloadedOffset)
                                        )
                                    }
                                }
                            } finally {
                                if (!cancelled && downloadedOffset > 0L) {
                                    runCatching {
                                        out.flush()
                                        out.fd.sync()
                                    }
                                }
                            }
                        }
                    }
                }
                if (cancelled) {
                    return CloudTransferResult(ok = false, cancelled = true, error = "已取消下载")
                }
            } finally {
                conn.disconnect()
            }

            if (totalSize > 0L && downloadedOffset != totalSize) {
                // 仅在字节数严格小于预期时保留检查点，防止异常超长响应写入非法断点。
                if (downloadedOffset in 1 until totalSize) {
                    saveCheckpoint(
                        resumeStatePath,
                        ResumeCheckpointData(transferId, totalSize, downloadedOffset)
                    )
                }
                return CloudTransferResult(
                    ok = false,
                    error = "下载内容不完整（已接收 $downloadedOffset/$totalSize 字节），请重试"
                )
            }
            try {
                moveAtomically(tmpFile, outFile)
            } catch (t: Throwable) {
                // 原子替换失败时保留原有目标文件与临时文件，避免先删后移导致数据丢失。
                val detail = WebDavTlsErrorFormatter.sanitize(t.message).ifEmpty { t.javaClass.simpleName }
                return CloudTransferResult(ok = false, error = "无法替换本地目标文件：$detail")
            }

            clearCheckpoint(resumeStatePath)
            emitDownloadProgress(callback, started, downloadedOffset, resumeOffset, downloadedOffset)
            val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
            val avgSpeed = (((downloadedOffset - resumeOffset) * 1000L) / elapsedMs).coerceAtLeast(0L)
            val digest = digestFileProvider(outFile.absolutePath, cancelFlagPath)
            CloudTransferResult(
                ok = true,
                bytesTransferred = downloadedOffset,
                resumedFromOffset = resumeOffset,
                elapsedMs = elapsedMs,
                avgSpeedBytesPerSec = avgSpeed,
                blake3 = digest
            )
        } catch (t: Throwable) {
            if (cancelled) {
                CloudTransferResult(ok = false, cancelled = true, error = "已取消下载")
            } else {
                // 捕获 Premature EOF / 连接重置等中断异常时保存有效断点，便于后续 Range 续传。
                if (transferId.isNotEmpty() && totalSize > 0L && downloadedOffset in 1 until totalSize) {
                    saveCheckpoint(
                        resumeStatePath,
                        ResumeCheckpointData(transferId, totalSize, downloadedOffset)
                    )
                }
                CloudTransferResult(ok = false, error = WebDavTlsErrorFormatter.fromThrowable(t))
            }
        }
    }

    /**
     * 通过 `PROPFIND`（`Depth: 1`）列出远程 WebDAV 目录内容。
     *
     * 由于标准 JVM `HttpURLConnection` 拒绝自定义 HTTP 方法（如 `PROPFIND`），
     * 此处直接通过标准 `Socket` / `SSLSocket`（开启 HTTPS 主机名校验）发送请求并解析 XML。
     *
     * @param host 服务器地址或完整 URL。
     * @param port 端口。
     * @param username 登录用户名。
     * @param password 登录密码（严禁写入日志）。
     * @param remotePath 远程目录路径。
     * @param useTls 是否启用 HTTPS/TLS。
     * @return 目录列举结果 [WebDavListResult]。
     */
    fun listDirectory(
        host: String,
        port: Int,
        username: String,
        password: String,
        remotePath: String,
        useTls: Boolean
    ): WebDavListResult {
        return try {
            val endpoint = WebDavEndpoint.parse(host, port, remotePath, useTls)
            val requestPath = WebDavEndpoint.encodePath(endpoint.basePath).let {
                if (it.endsWith("/")) it else "$it/"
            }
            val bodyBytes = PROPFIND_REQUEST_BODY.toByteArray(Charsets.UTF_8)
            val authHeader = buildBasicAuthHeader(username, password)
            val (code, responseBody) = sendRawWebDavRequest(
                endpoint = endpoint,
                method = "PROPFIND",
                encodedPath = requestPath,
                extraHeaders = buildString {
                    if (authHeader != null) append("Authorization: ").append(authHeader).append("\r\n")
                    append("Depth: 1\r\n")
                    append("Content-Type: application/xml; charset=utf-8\r\n")
                    append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                },
                body = bodyBytes
            )
            if (code != 207 && code !in 200..299) {
                return WebDavListResult(
                    ok = false,
                    error = WebDavTlsErrorFormatter.fromHttpStatus("列出目录", code)
                )
            }
            val entries = parsePropfindXml(responseBody, endpoint.basePath)
            WebDavListResult(ok = true, entries = entries)
        } catch (t: Throwable) {
            WebDavListResult(ok = false, error = WebDavTlsErrorFormatter.fromThrowable(t))
        }
    }

    /**
     * 打开配置好超时、Basic 认证与禁止跨站自动重定向的 HTTP/HTTPS 连接。
     */
    private fun openConnection(
        urlString: String,
        method: String,
        username: String,
        password: String
    ): HttpURLConnection {
        val url = URL(urlString)
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.useCaches = false
        // 禁止自动跟随重定向，防止 Basic 认证头意外泄露给第三方域名。
        conn.instanceFollowRedirects = false
        buildBasicAuthHeader(username, password)?.let {
            conn.setRequestProperty("Authorization", it)
        }
        conn.setRequestProperty("User-Agent", "CrateBackup-WebDAV/1.0")
        if (conn is HttpsURLConnection) {
            // 显式保留系统默认 SSLSocketFactory 与 HostnameVerifier，确保严格校验证书链与域名。
            conn.sslSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
            conn.hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
        }
        return conn
    }

    /**
     * 发送 `HEAD` 请求探测远端文件大小（字节）；文件不存在或响应无长度时返回 `null`。
     */
    private fun headRemoteSize(fileUrl: String, username: String, password: String): Long? {
        return try {
            val conn = openConnection(fileUrl, "HEAD", username, password)
            try {
                if (conn.responseCode == 200) {
                    conn.contentLengthLong.takeIf { it >= 0L }
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 逐级尽力发送 `MKCOL` 创建远端目录；若服务端已存在或运行时不支持 `MKCOL` 则安全忽略。
     */
    private fun ensureDirectories(endpoint: WebDavEndpoint, username: String, password: String) {
        val segments = endpoint.basePath.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        var prefix = ""
        val authHeader = buildBasicAuthHeader(username, password)
        for (segment in segments) {
            prefix += "/$segment"
            try {
                val conn = openConnection(endpoint.buildDirectoryUrl(prefix), "MKCOL", username, password)
                try {
                    // 读取响应码触发请求发送，201/405 均视为目录可用。
                    conn.responseCode
                } finally {
                    conn.disconnect()
                }
            } catch (_: ProtocolException) {
                // 标准 OpenJDK 等环境拒绝 HttpURLConnection.setRequestMethod("MKCOL")，改用原始套接字。
                try {
                    val encoded = WebDavEndpoint.encodePath(prefix).let {
                        if (it.endsWith("/")) it else "$it/"
                    }
                    sendRawWebDavRequest(
                        endpoint = endpoint,
                        method = "MKCOL",
                        encodedPath = encoded,
                        extraHeaders = if (authHeader != null) "Authorization: $authHeader\r\n" else "",
                        body = null
                    )
                } catch (_: Throwable) {
                    // 目录可能已存在，忽略并交由后续 PUT 的状态码统一诊断。
                }
            } catch (_: Throwable) {
                // 尽力而为创建目录，避免在部分只读/预设根目录的网盘上提前失败。
            }
        }
    }

    /**
     * 通过标准 `Socket` 或开启严格域名校验的 `SSLSocket` 发送扩展 WebDAV 方法（如 `PROPFIND`、`MKCOL`）。
     */
    private fun sendRawWebDavRequest(
        endpoint: WebDavEndpoint,
        method: String,
        encodedPath: String,
        extraHeaders: String,
        body: ByteArray?
    ): Pair<Int, String> {
        val socket = openRawSocket(endpoint)
        socket.use { sock ->
            sock.soTimeout = readTimeoutMs
            val out = sock.getOutputStream()
            val reqHead = buildString {
                append(method).append(' ').append(encodedPath).append(" HTTP/1.1\r\n")
                append("Host: ").append(endpoint.hostHeaderValue()).append("\r\n")
                append("User-Agent: CrateBackup-WebDAV/1.0\r\n")
                append(extraHeaders)
                append("Connection: close\r\n\r\n")
            }
            out.write(reqHead.toByteArray(Charsets.UTF_8))
            if (body != null && body.isNotEmpty()) {
                out.write(body)
            }
            out.flush()

            val reader = BufferedInputStream(sock.getInputStream(), IO_BUFFER_SIZE)
            val statusLine = readAsciiLine(reader)
                ?: throw IOException("WebDAV 服务端提前关闭连接")
            val statusCode = statusLine.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull()
                ?: throw IOException("WebDAV 响应状态行格式异常")

            var isChunked = false
            var contentLength = -1L
            while (true) {
                val line = readAsciiLine(reader) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    if (key == "content-length") {
                        val parsed = value.toLongOrNull()
                        if (parsed == null || parsed < 0L) {
                            throw IOException("WebDAV 响应 Content-Length 格式无效")
                        }
                        contentLength = parsed
                    } else if (key == "transfer-encoding" && value.contains("chunked", ignoreCase = true)) {
                        isChunked = true
                    }
                }
            }

            val responseBytes = when {
                isChunked -> readChunkedBody(reader, MAX_CONTROL_RESPONSE_BYTES)
                contentLength >= 0L -> {
                    if (contentLength > MAX_CONTROL_RESPONSE_BYTES.toLong()) {
                        throw IOException("WebDAV 响应体超过安全上限（16 MiB）")
                    }
                    readFixedBody(reader, contentLength.toInt())
                }
                else -> readBoundedBody(reader, MAX_CONTROL_RESPONSE_BYTES)
            }
            return statusCode to String(responseBytes, Charsets.UTF_8)
        }
    }

    /**
     * 建立原始 TCP 或 TLS 套接字；TLS 模式下显式启用 SNI 与 `HTTPS` 主机名校验。
     *
     * @param endpoint 已规范化的 WebDAV 连接端点。
     * @return 已完成连接（及 TLS 握手）的套接字。
     */
    private fun openRawSocket(endpoint: WebDavEndpoint): Socket {
        val plain = Socket()
        var sslSocket: SSLSocket? = null
        return try {
            plain.connect(InetSocketAddress(endpoint.host, endpoint.port), connectTimeoutMs)
            plain.soTimeout = readTimeoutMs
            if (!endpoint.useTls) {
                plain
            } else {
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val created = factory.createSocket(plain, endpoint.host, endpoint.port, true) as SSLSocket
                sslSocket = created
                val params: SSLParameters = created.sslParameters
                // 显式开启 HTTPS 主机名校验，防止中间人证书冒充。
                params.endpointIdentificationAlgorithm = "HTTPS"
                created.sslParameters = params
                created.startHandshake()
                created
            }
        } catch (t: Throwable) {
            // createSocket 或 startHandshake 失败时必须回收底层 TCP 套接字，避免 fd 泄漏。
            runCatching { sslSocket?.close() }
            runCatching { plain.close() }
            throw t
        }
    }

    /**
     * 上报下载进度回调。
     */
    private fun emitDownloadProgress(
        callback: BackupProgressCallback,
        startedNs: Long,
        currentOffset: Long,
        resumeOffset: Long,
        totalSize: Long
    ) {
        val elapsedSec = ((System.nanoTime() - startedNs) / 1_000_000_000.0).coerceAtLeast(0.001)
        val speed = ((currentOffset - resumeOffset) / elapsedSec).toLong().coerceAtLeast(0L)
        val chunkIdx = if (totalSize > 0L) ((currentOffset * 64L) / totalSize).toInt().coerceIn(0, 64) else 0
        callback.onProgress(chunkIdx, 64, currentOffset, totalSize, speed)
    }

    /**
     * 构造 HTTP Basic 认证头取值（内部编码，严禁写入日志或错误文案）。
     */
    private fun buildBasicAuthHeader(username: String, password: String): String? {
        if (username.isEmpty() && password.isEmpty()) return null
        val encoded = Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
        return "Basic $encoded"
    }

    /**
     * 检查取消标志文件是否存在。
     */
    private fun isCancelled(cancelFlagPath: String): Boolean {
        val trimmed = cancelFlagPath.trim()
        return trimmed.isNotEmpty() && File(trimmed).exists()
    }

    /**
     * 断点续传检查点内部数据结构（与 Rust 侧 `.resume.json` 字段保持兼容）。
     */
    private data class ResumeCheckpointData(
        val transferId: String,
        val fileSize: Long,
        val offsetBytes: Long
    )

    /**
     * 以显式 UTF-8 读取 `.resume.json` 检查点；不存在或损坏时安全返回 `null`。
     */
    private fun loadCheckpoint(path: String): ResumeCheckpointData? {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return null
        val file = File(trimmed)
        if (!file.exists() || !file.isFile) return null
        return try {
            val text = file.readText(Charsets.UTF_8)
            val json = JSONObject(text)
            ResumeCheckpointData(
                transferId = json.optString("transferId", ""),
                fileSize = json.optLong("fileSize", 0L),
                offsetBytes = json.optLong("offsetBytes", 0L)
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 以显式 UTF-8 原子写入 `.resume.json` 检查点；替换失败时清理临时文件并保留旧检查点。
     *
     * @param path 检查点文件路径。
     * @param data 待持久化的检查点数据。
     */
    private fun saveCheckpoint(path: String, data: ResumeCheckpointData) {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return
        val tmp = File("$trimmed.tmp")
        try {
            val dst = File(trimmed)
            dst.parentFile?.let { if (!it.exists()) it.mkdirs() }
            val json = JSONObject()
                .put("transferId", data.transferId)
                .put("fileSize", data.fileSize)
                .put("offsetBytes", data.offsetBytes)
            tmp.writeText(json.toString(), Charsets.UTF_8)
            moveAtomically(tmp, dst)
        } catch (_: Throwable) {
            // 替换失败时清理临时文件，保留原检查点且不中断流式传输主流程。
            runCatching { tmp.delete() }
        }
    }

    /**
     * 通过 `ATOMIC_MOVE` 原子替换目标文件；文件系统不支持时安全回退为 `REPLACE_EXISTING`。
     *
     * @param source 同目录下的临时源文件。
     * @param target 最终目标文件。
     */
    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    /**
     * 传输完成后清理不再需要的 `.resume.json` 检查点文件。
     */
    private fun clearCheckpoint(path: String) {
        val trimmed = path.trim()
        if (trimmed.isNotEmpty()) {
            File(trimmed).delete()
        }
    }

    companion object {
        /** 默认连接与读写超时（毫秒）。 */
        const val DEFAULT_TIMEOUT_MS = 15_000

        /** 流式读写缓冲大小（256 KiB）。 */
        private const val IO_BUFFER_SIZE = 256 * 1024

        /** 断点续传检查点持久化间隔（1 MiB）。 */
        private const val CHECKPOINT_FLUSH_BYTES = 1024L * 1024L

        /** 进度回调最小节流间隔（120 毫秒）。 */
        private const val PROGRESS_INTERVAL_NS = 120_000_000L

        /** 原始 WebDAV 控制请求（`PROPFIND` / `MKCOL`）响应体安全上限（16 MiB）。 */
        internal const val MAX_CONTROL_RESPONSE_BYTES = 16 * 1024 * 1024

        /** HTTP 响应头单行字节上限（64 KiB），防止畸形服务端耗尽内存。 */
        private const val MAX_HEADER_LINE_BYTES = 64 * 1024

        /** HTTP `Content-Range: bytes start-end/total` 解析正则。 */
        private val CONTENT_RANGE_REGEX = Regex("""^\s*bytes\s+(\d+)-(\d+)/(\d+|\*)\s*$""", RegexOption.IGNORE_CASE)

        /** `PROPFIND` 目录列举请求体。 */
        private const val PROPFIND_REQUEST_BODY =
            """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/></d:prop></d:propfind>"""

        /**
         * 解析 HTTP `Content-Range` 响应头并校验字节区间合法性。
         *
         * @param header 原始 `Content-Range` 响应头值。
         * @return 成功时返回 `(起始偏移, 可选总字节数)`；缺失或格式非法时返回 `null`。
         */
        internal fun parseContentRange(header: String?): Pair<Long, Long?>? {
            if (header.isNullOrBlank()) return null
            val match = CONTENT_RANGE_REGEX.matchEntire(header) ?: return null
            val start = match.groupValues[1].toLongOrNull() ?: return null
            val end = match.groupValues[2].toLongOrNull() ?: return null
            if (start < 0L || end < start) return null
            val totalText = match.groupValues[3]
            val total = if (totalText == "*") {
                null
            } else {
                val parsed = totalText.toLongOrNull() ?: return null
                if (parsed <= end) return null
                parsed
            }
            return start to total
        }

        /**
         * 默认 BLAKE3 摘要计算实现：当 Rust 原生库已加载时复用 `nativeDigestFile`，否则返回空串。
         */
        private fun defaultBlake3Digest(filePath: String, cancelFlagPath: String): String {
            if (!RustBackupBridge.isNativeLoaded) return ""
            return try {
                val raw = RustBackupBridge.nativeDigestFile(filePath, "blake3", cancelFlagPath)
                val json = JSONObject(raw)
                if (json.optBoolean("ok", false)) json.optString("digest", "") else ""
            } catch (_: Throwable) {
                ""
            }
        }

        /**
         * 从字节流中读取一行以 CRLF 或 LF 结尾的头部文本，并限制单行最大字节数。
         *
         * @param input 响应缓冲输入流。
         * @return 去除行尾换行后的文本；已到达 EOF 时返回 `null`。
         * @throws IOException 当单行长度超出 [MAX_HEADER_LINE_BYTES] 时抛出。
         */
        private fun readAsciiLine(input: BufferedInputStream): String? {
            val out = ByteArrayOutputStream()
            var readAny = false
            while (true) {
                val b = input.read()
                if (b == -1) return if (readAny) out.toString(Charsets.UTF_8.name()) else null
                readAny = true
                if (b == '\n'.code) break
                if (b != '\r'.code) {
                    if (out.size() >= MAX_HEADER_LINE_BYTES) {
                        throw IOException("WebDAV 响应头单行长度超出安全上限")
                    }
                    out.write(b)
                }
            }
            return out.toString(Charsets.UTF_8.name())
        }

        /**
         * 按块流式读取固定长度 HTTP 响应体，避免服务端虚报大长度时一次性预分配大数组。
         *
         * @param input 响应缓冲输入流。
         * @param length 预期读取字节数。
         * @return 实际读取到的响应字节数组。
         */
        internal fun readFixedBody(input: BufferedInputStream, length: Int): ByteArray {
            if (length <= 0) return ByteArray(0)
            val out = ByteArrayOutputStream(minOf(length, 8192))
            val chunk = ByteArray(minOf(length, 16 * 1024))
            var remaining = length
            while (remaining > 0) {
                val n = input.read(chunk, 0, minOf(chunk.size, remaining))
                if (n <= 0) break
                out.write(chunk, 0, n)
                remaining -= n
            }
            return out.toByteArray()
        }

        /**
         * 读取无 `Content-Length` 且非 chunked 的 HTTP 响应体，并严格执行上限保护。
         *
         * @param input 响应缓冲输入流。
         * @param maxBytes 允许读取的最大字节数。
         * @return 完整响应字节数组。
         * @throws IOException 当响应体超出 [maxBytes] 时抛出。
         */
        internal fun readBoundedBody(input: BufferedInputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(chunk)
                if (n <= 0) break
                total += n
                if (total > maxBytes.toLong()) {
                    throw IOException("WebDAV 响应体超过安全上限")
                }
                out.write(chunk, 0, n)
            }
            return out.toByteArray()
        }

        /**
         * 读取 `Transfer-Encoding: chunked` HTTP 响应体，校验分块长度并强制限制总字节上限。
         *
         * @param input 响应缓冲输入流。
         * @param maxBytes 允许累计读取的最大字节数。
         * @return 解码后的完整响应字节数组。
         * @throws IOException 当分块长度非法或总字节超出 [maxBytes] 时抛出。
         */
        internal fun readChunkedBody(
            input: BufferedInputStream,
            maxBytes: Int = MAX_CONTROL_RESPONSE_BYTES
        ): ByteArray {
            val out = ByteArrayOutputStream()
            var totalRead = 0L
            while (true) {
                val sizeLine = readAsciiLine(input)
                    ?: throw IOException("WebDAV 分块响应提前结束，缺少终止块")
                val size = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                    ?: throw IOException("WebDAV 分块响应长度格式无效")
                if (size < 0L) {
                    throw IOException("WebDAV 分块响应长度不能为负数")
                }
                if (size == 0L) break
                // 使用减法比较避免 Long/Int 加法溢出绕过上限校验。
                if (size > maxBytes.toLong() - totalRead) {
                    throw IOException("WebDAV 响应体超过安全上限")
                }
                val expectedChunkBytes = size.toInt()
                val body = readFixedBody(input, expectedChunkBytes)
                if (body.size < expectedChunkBytes) {
                    throw IOException("WebDAV 分块响应体被截断")
                }
                totalRead += body.size
                out.write(body)
                // 跳过并校验每个 chunk 末尾的 CRLF 结束行。
                readAsciiLine(input)
                    ?: throw IOException("WebDAV 分块响应缺少分块结束符")
            }
            return out.toByteArray()
        }

        /**
         * 安全解析 WebDAV `PROPFIND` 多状态 XML 响应（禁用外部实体以防 XXE）。
         *
         * @param xmlText UTF-8 编码的 `PROPFIND` 响应体。
         * @param basePath 当前查询的远程目录路径（用于过滤自身目录项）。
         * @return 解析出的 [WebDavDirectoryEntry] 列表。
         */
        internal fun parsePropfindXml(xmlText: String, basePath: String): List<WebDavDirectoryEntry> {
            if (xmlText.isBlank()) return emptyList()
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(xmlText)))
            val responses = doc.getElementsByTagNameNS("*", "response")
            val normBase = basePath.trimEnd('/').ifEmpty { "/" }
            val result = ArrayList<WebDavDirectoryEntry>(responses.length)

            for (i in 0 until responses.length) {
                val node = responses.item(i) as? Element ?: continue
                val rawHref = node.getElementsByTagNameNS("*", "href").item(0)?.textContent?.trim()
                    .orEmpty()
                if (rawHref.isEmpty()) continue
                val decodedPath = runCatching {
                    URI(rawHref).path
                }.getOrDefault(rawHref).ifEmpty { "/" }
                val normItem = decodedPath.trimEnd('/').ifEmpty { "/" }
                // 跳过目录自身条目，仅保留子级文件与子目录。
                if (normItem == normBase) continue
                val isDir = node.getElementsByTagNameNS("*", "collection").length > 0 ||
                    decodedPath.endsWith("/")
                val name = normItem.substringAfterLast('/')
                if (name.isEmpty()) continue
                val sizeText = node.getElementsByTagNameNS("*", "getcontentlength").item(0)?.textContent?.trim()
                val size = sizeText?.toLongOrNull()
                result.add(
                    WebDavDirectoryEntry(
                        name = name,
                        path = decodedPath,
                        isDirectory = isDir,
                        contentLength = if (isDir) null else size
                    )
                )
            }
            return result
        }
    }
}
