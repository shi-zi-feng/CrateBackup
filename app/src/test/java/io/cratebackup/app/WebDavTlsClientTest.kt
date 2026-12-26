package io.cratebackup.app

import com.sun.net.httpserver.HttpServer
import io.cratebackup.app.data.WebDavEndpoint
import io.cratebackup.app.data.WebDavTlsClient
import io.cratebackup.app.data.WebDavTlsErrorFormatter
import io.cratebackup.app.nativebridge.BackupProgressCallback
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.concurrent.thread

/**
 * [WebDavEndpoint]、[WebDavTlsErrorFormatter] 与 [WebDavTlsClient] 的单元测试。
 *
 * 覆盖 URL/IPv6 解析、TLS 默认端口联动切换、敏感凭据脱敏、中文错误映射以及
 * 基于本机回环 HTTP 服务的连接测试、上传、下载、`Range` 断点续传、取消与 `PROPFIND` 列举。
 */
class WebDavTlsClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 验证纯域名与 TLS 开关组合时默认采用 HTTPS 443 端口并规范化目录路径。
     * 防止回归：切换为 HTTPS 后仍误拼 `http://` 或遗漏规范斜杠。
     */
    @Test
    fun parseBareHostWithTlsUsesHttpsDefaultPort() {
        val ep = WebDavEndpoint.parse("dav.example.com", 0, "CrateBackup/v1/", useTls = true)
        assertTrue(ep.useTls)
        assertEquals("https", ep.scheme)
        assertEquals("dav.example.com", ep.host)
        assertEquals(443, ep.port)
        assertEquals("/CrateBackup/v1", ep.basePath)
        assertEquals("https://dav.example.com:443/CrateBackup/v1/", ep.buildDirectoryUrl())
        assertEquals("dav.example.com", ep.hostHeaderValue())
    }

    /**
     * 验证粘贴完整 `https://` URL 时优先采用 URL 协议与自定义端口，并正确合并基础路径。
     * 防止回归：用户粘贴完整 HTTPS 地址但开关未打开或端口仍为 80 时导致请求失败。
     */
    @Test
    fun parseFullHttpsUrlOverridesSwitchAndMergesPath() {
        val ep = WebDavEndpoint.parse(
            rawHost = "https://nas.local:8443/dav/",
            rawPort = 80,
            rawRemotePath = "/CrateBackup",
            useTls = false
        )
        assertTrue(ep.useTls)
        assertEquals("nas.local", ep.host)
        assertEquals(8443, ep.port)
        assertEquals("/dav/CrateBackup", ep.basePath)
        assertEquals("https://nas.local:8443/dav/CrateBackup/app%20%E5%A4%87%E4%BB%BD.cbak", ep.buildFileUrl("app 备份.cbak"))
        assertEquals("nas.local:8443", ep.hostHeaderValue())
    }

    /**
     * 验证 IPv6 字面量（带括号或不带括号）均可被正确解析并回拼方括号。
     * 防止回归：IPv6 地址被误拆分为 `主机:端口`。
     */
    @Test
    fun parseIpv6HostFormatsCorrectly() {
        val bare = WebDavEndpoint.parse("::1", 5006, "/backup", useTls = true)
        assertEquals("::1", bare.host)
        assertEquals(5006, bare.port)
        assertEquals("https://[::1]:5006/backup/", bare.buildDirectoryUrl())

        val bracketed = WebDavEndpoint.parse("[::1]", 5005, "/backup", useTls = false)
        assertEquals("::1", bracketed.host)
        assertEquals(5005, bracketed.port)
        assertEquals("http://[::1]:5005/backup/", bracketed.buildDirectoryUrl())
    }

    /**
     * 验证远程文件名包含路径穿越字符时抛出异常。
     * 防止回归：恶意文件名跳出目标备份目录。
     */
    @Test(expected = IllegalArgumentException::class)
    fun joinRemotePathRejectsTraversal() {
        WebDavEndpoint.joinRemotePath("/CrateBackup", "../secret.cbak")
    }

    /**
     * 验证 `WebDavEndpoint.parse` 拒绝 URL 内嵌的 `userInfo` 且错误消息不回显凭据内容。
     * 防止回归：注释声称拒绝但实际忽略，导致凭据意外留在地址配置中。
     */
    @Test
    fun parseRejectsEmbeddedUserInfoWithoutLeakingSecret() {
        var thrown: IllegalArgumentException? = null
        try {
            WebDavEndpoint.parse("https://alice:superSecret@dav.example.com/dav", 443, "", useTls = true)
        } catch (e: IllegalArgumentException) {
            thrown = e
        }
        val err = requireNotNull(thrown)
        assertFalse(err.message.orEmpty().contains("superSecret"))
        assertFalse(err.message.orEmpty().contains("alice"))

        var emptyUserThrown: IllegalArgumentException? = null
        try {
            WebDavEndpoint.parse("https://@dav.example.com/dav", 443, "", useTls = true)
        } catch (e: IllegalArgumentException) {
            emptyUserThrown = e
        }
        assertTrue(emptyUserThrown != null)
    }

    /**
     * 验证 `joinRemotePath` 按路径分段校验穿越片段，允许文件名包含 `..` 子串同时拦截 `.`、`..` 与空字节。
     * 防止回归：误拦截 `a..b.cbak` 等合法备份文件名或漏防目录穿越段。
     */
    @Test
    fun joinRemotePathAllowsDoubleDotInNameAndRejectsInvalidSegments() {
        assertEquals("/CrateBackup/a..b.cbak", WebDavEndpoint.joinRemotePath("/CrateBackup", "a..b.cbak"))
        assertEquals("/CrateBackup/v1..2/a..b.cbak", WebDavEndpoint.joinRemotePath("/CrateBackup/v1..2", "a..b.cbak"))

        val invalidPairs = listOf(
            "/CrateBackup" to ".",
            "/CrateBackup" to "..",
            "/CrateBackup" to "sub/file.cbak",
            "/CrateBackup" to "sub\\file.cbak",
            "/CrateBackup" to "bad\u0000.cbak",
            "/CrateBackup/../etc" to "file.cbak",
            "/CrateBackup/./sub" to "file.cbak",
            "/CrateBackup/bad\u0000dir" to "file.cbak"
        )
        for ((dir, name) in invalidPairs) {
            var rejected = false
            try {
                WebDavEndpoint.joinRemotePath(dir, name)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("期望拒绝 dir=$dir, name=$name", rejected)
        }
    }

    /**
     * 验证 `Content-Range` 解析器严格检查起始偏移、结束偏移与总长度合法性。
     * 防止回归：错位或畸形 `Content-Range` 导致 HTTP `206` 续传拼接损坏文件。
     */
    @Test
    fun parseContentRangeValidatesBounds() {
        assertEquals(32L to 64L, WebDavTlsClient.parseContentRange("bytes 32-63/64"))
        assertEquals(0L to 1L, WebDavTlsClient.parseContentRange("bytes 0-0/1"))
        assertEquals(10L to null, WebDavTlsClient.parseContentRange("bytes 10-19/*"))

        assertNull(WebDavTlsClient.parseContentRange(null))
        assertNull(WebDavTlsClient.parseContentRange(""))
        assertNull(WebDavTlsClient.parseContentRange("bytes 10-5/20"))
        assertNull(WebDavTlsClient.parseContentRange("bytes 10-20/20"))
        assertNull(WebDavTlsClient.parseContentRange("items 0-5/10"))
    }

    /**
     * 验证原始 WebDAV 响应体读取辅助函数能够正确解码分块响应并强制执行上限保护。
     * 防止回归：恶意服务端返回超大 `Content-Length` 或分块流引发 OOM。
     */
    @Test
    fun rawResponseBodyHelpersEnforceSizeCaps() {
        val chunkedPayload = "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n".toByteArray(Charsets.UTF_8)
        val decoded = WebDavTlsClient.readChunkedBody(
            BufferedInputStream(ByteArrayInputStream(chunkedPayload)),
            maxBytes = 64
        )
        assertEquals("hello world", String(decoded, Charsets.UTF_8))

        val oversizedChunked = "10\r\n0123456789abcdef\r\n0\r\n\r\n".toByteArray(Charsets.UTF_8)
        assertThrowsIo {
            WebDavTlsClient.readChunkedBody(BufferedInputStream(ByteArrayInputStream(oversizedChunked)), maxBytes = 8)
        }

        val negativeChunk = "-1\r\n\r\n".toByteArray(Charsets.UTF_8)
        assertThrowsIo {
            WebDavTlsClient.readChunkedBody(BufferedInputStream(ByteArrayInputStream(negativeChunk)), maxBytes = 64)
        }

        val invalidHexChunk = "zz\r\n\r\n".toByteArray(Charsets.UTF_8)
        assertThrowsIo {
            WebDavTlsClient.readChunkedBody(BufferedInputStream(ByteArrayInputStream(invalidHexChunk)), maxBytes = 64)
        }

        val missingTerminatorChunk = "5\r\nhello\r\n".toByteArray(Charsets.UTF_8)
        assertThrowsIo {
            WebDavTlsClient.readChunkedBody(BufferedInputStream(ByteArrayInputStream(missingTerminatorChunk)), maxBytes = 64)
        }

        val truncatedChunkBody = "5\r\nhe".toByteArray(Charsets.UTF_8)
        assertThrowsIo {
            WebDavTlsClient.readChunkedBody(BufferedInputStream(ByteArrayInputStream(truncatedChunkBody)), maxBytes = 64)
        }

        val missingChunkCrlf = "5\r\nhello".toByteArray(Charsets.UTF_8)
        assertThrowsIo {
            WebDavTlsClient.readChunkedBody(BufferedInputStream(ByteArrayInputStream(missingChunkCrlf)), maxBytes = 64)
        }

        assertThrowsIo {
            WebDavTlsClient.readBoundedBody(
                BufferedInputStream(ByteArrayInputStream(ByteArray(32))),
                maxBytes = 16
            )
        }

        val partial = WebDavTlsClient.readFixedBody(
            BufferedInputStream(ByteArrayInputStream("abc".toByteArray(Charsets.UTF_8))),
            length = 1024
        )
        assertEquals("abc", String(partial, Charsets.UTF_8))
    }

    /**
     * 验证 HTTPS 开关切换时仅自动联动默认端口（443 <-> 80），保留用户自定义端口。
     * 防止回归：关闭或开启 HTTPS 时误覆盖群晖/Alist 等自定义端口。
     */
    @Test
    fun togglePortForTlsSwitchesOnlyDefaults() {
        assertEquals(80, WebDavEndpoint.togglePortForTls(443, enableTls = false))
        assertEquals(443, WebDavEndpoint.togglePortForTls(80, enableTls = true))
        assertEquals(443, WebDavEndpoint.togglePortForTls(0, enableTls = true))
        assertEquals(80, WebDavEndpoint.togglePortForTls(0, enableTls = false))
        assertEquals(5006, WebDavEndpoint.togglePortForTls(5006, enableTls = true))
        assertEquals(5006, WebDavEndpoint.togglePortForTls(5006, enableTls = false))
    }

    /**
     * 验证错误格式化器会脱敏 `Basic`/`Bearer` 令牌与 URL 内嵌凭据，并将常见网络/TLS 异常映射为中文提示。
     * 防止回归：错误弹窗或 Toast 泄露用户密码或展示晦涩英文异常栈。
     */
    @Test
    fun errorFormatterSanitizesCredentialsAndMapsTlsErrors() {
        val raw = "Failed calling https://alice:superSecret@dav.example.com header Basic YWxpY2U6c3VwZXJTZWNyZXQ= Bearer tok_123"
        val sanitized = WebDavTlsErrorFormatter.sanitize(raw)
        assertFalse(sanitized.contains("superSecret"))
        assertFalse(sanitized.contains("YWxpY2U6c3VwZXJTZWNyZXQ="))
        assertFalse(sanitized.contains("tok_123"))
        assertTrue(sanitized.contains("Basic ***"))
        assertTrue(sanitized.contains("Bearer ***"))
        assertTrue(sanitized.contains("https://***@"))

        val certErr = SSLHandshakeException("PKIX path building failed").apply {
            initCause(CertPathValidatorException("expired"))
        }
        assertTrue(WebDavTlsErrorFormatter.fromThrowable(certErr).contains("证书"))
        assertTrue(WebDavTlsErrorFormatter.fromThrowable(SSLPeerUnverifiedException("bad host")).contains("域名"))
        assertTrue(WebDavTlsErrorFormatter.fromThrowable(UnknownHostException("no host")).contains("解析"))
        assertTrue(WebDavTlsErrorFormatter.fromThrowable(SocketTimeoutException("timeout")).contains("超时"))
        assertTrue(WebDavTlsErrorFormatter.fromHttpStatus("连接", 401).contains("认证失败"))
        assertTrue(WebDavTlsErrorFormatter.fromHttpStatus("上传", 507).contains("空间不足"))
    }

    /**
     * 验证 `PROPFIND` XML 响应解析能够过滤目录自身并正确识别子目录与文件大小。
     * 防止回归：列出目录时重复显示当前目录自身或丢失中文文件名。
     */
    @Test
    fun parsePropfindXmlFiltersSelfAndParsesEntries() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/CrateBackup/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/CrateBackup/sub/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/CrateBackup/demo%201.cbak</d:href>
                <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>4096</d:getcontentlength></d:prop></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val entries = WebDavTlsClient.parsePropfindXml(xml, "/CrateBackup")
        assertEquals(2, entries.size)
        assertEquals("sub", entries[0].name)
        assertTrue(entries[0].isDirectory)
        assertEquals("demo 1.cbak", entries[1].name)
        assertFalse(entries[1].isDirectory)
        assertEquals(4096L, entries[1].contentLength)
    }

    /**
     * 使用本机回环 HTTP 服务验证 `WebDavTlsClient` 的连通性测试、上传、下载、`Range` 断点续传与取消流程。
     * 防止回归：传输路径出现截断、头部缺失、检查点未清理或认证错误透传凭据。
     */
    @Test
    fun loopbackWebDavTestUploadDownloadResumeAndCancel() {
        val store = mutableMapOf<String, ByteArray>()
        val rangeHitCount = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port

        server.createContext("/CrateBackup") { exchange ->
            val method = exchange.requestMethod
            val path = exchange.requestURI.path
            when (method) {
                "OPTIONS" -> {
                    val auth = exchange.requestHeaders.getFirst("Authorization")
                    if (auth == "Basic dXNlcjpwYXNz") {
                        exchange.responseHeaders.add("DAV", "1, 2")
                        exchange.sendResponseHeaders(200, -1)
                    } else {
                        exchange.sendResponseHeaders(401, -1)
                    }
                }
                "HEAD" -> {
                    val data = store[path]
                    if (data != null) {
                        exchange.responseHeaders.add("Content-Length", data.size.toString())
                        exchange.sendResponseHeaders(200, -1)
                    } else {
                        exchange.sendResponseHeaders(404, -1)
                    }
                }
                "PUT" -> {
                    val bytes = exchange.requestBody.readBytes()
                    store[path] = bytes
                    exchange.sendResponseHeaders(201, -1)
                }
                "GET" -> {
                    val data = store[path]
                    if (data == null) {
                        exchange.sendResponseHeaders(404, -1)
                    } else {
                        val range = exchange.requestHeaders.getFirst("Range")
                        if (range != null && range.startsWith("bytes=")) {
                            rangeHitCount.incrementAndGet()
                            val start = range.removePrefix("bytes=").substringBefore("-").toInt()
                            val slice = data.copyOfRange(start, data.size)
                            exchange.responseHeaders.add("Content-Range", "bytes $start-${data.size - 1}/${data.size}")
                            exchange.sendResponseHeaders(206, slice.size.toLong())
                            exchange.responseBody.use { it.write(slice) }
                        } else {
                            exchange.sendResponseHeaders(200, data.size.toLong())
                            exchange.responseBody.use { it.write(data) }
                        }
                    }
                }
                else -> exchange.sendResponseHeaders(405, -1)
            }
            exchange.close()
        }
        server.start()

        try {
            val client = WebDavTlsClient(
                connectTimeoutMs = 3_000,
                readTimeoutMs = 3_000,
                digestFileProvider = { _, _ -> "mock-blake3" }
            )
            val noopCallback = object : BackupProgressCallback {
                override fun onProgress(
                    chunkIndex: Int,
                    totalChunks: Int,
                    bytesProcessed: Long,
                    totalBytes: Long,
                    speedBytesPerSec: Long
                ) = Unit
            }

            // 1. 认证通过与认证失败测试
            val okTest = client.testConnection("127.0.0.1", port, "user", "pass", "/CrateBackup", useTls = false)
            assertTrue(okTest.ok)
            assertTrue(okTest.serverBanner.contains("DAV:1, 2"))

            val badTest = client.testConnection("127.0.0.1", port, "user", "wrongSecretPwd", "/CrateBackup", useTls = false)
            assertFalse(badTest.ok)
            val badError = requireNotNull(badTest.error)
            assertTrue(badError.contains("401"))
            assertFalse(badError.contains("wrongSecretPwd"))

            // 2. 上传测试
            val payload = ByteArray(128 * 1024) { (it * 31 % 251).toByte() }
            val srcFile = File(tempFolder.root, "sample.cbak").apply { writeBytes(payload) }
            val upResume = File(tempFolder.root, "up.resume.json")
            val cancelFlag = File(tempFolder.root, "cancel.flag")

            val upRes = client.upload(
                host = "127.0.0.1",
                port = port,
                username = "user",
                password = "pass",
                remotePath = "/CrateBackup",
                useTls = false,
                localFilePath = srcFile.absolutePath,
                remoteFileName = "sample.cbak",
                resumeStatePath = upResume.absolutePath,
                cancelFlagPath = cancelFlag.absolutePath,
                callback = noopCallback
            )
            assertTrue(upRes.ok)
            assertEquals(payload.size.toLong(), upRes.bytesTransferred)
            assertEquals("mock-blake3", upRes.blake3)
            assertArrayEquals(payload, store["/CrateBackup/sample.cbak"])

            // 3. 全量下载测试
            val downFile = File(tempFolder.root, "downloaded.cbak")
            val downResume = File(tempFolder.root, "down.resume.json")
            val downRes = client.download(
                host = "127.0.0.1",
                port = port,
                username = "user",
                password = "pass",
                remotePath = "/CrateBackup",
                useTls = false,
                remoteFileName = "sample.cbak",
                localOutputPath = downFile.absolutePath,
                resumeStatePath = downResume.absolutePath,
                cancelFlagPath = cancelFlag.absolutePath,
                callback = noopCallback
            )
            assertTrue(downRes.ok)
            assertEquals(0L, downRes.resumedFromOffset)
            assertArrayEquals(payload, downFile.readBytes())

            // 4. Range 断点续传下载测试
            val resumeFile = File(tempFolder.root, "resumed.cbak")
            val resumeTmp = File("${resumeFile.absolutePath}.tmp")
            val splitOffset = 32 * 1024
            resumeTmp.writeBytes(payload.copyOfRange(0, splitOffset))
            downResume.writeText(
                """{"transferId":"webdav:down:127.0.0.1:/CrateBackup/sample.cbak","fileSize":${payload.size},"offsetBytes":$splitOffset}""",
                Charsets.UTF_8
            )
            val resumeRes = client.download(
                host = "127.0.0.1",
                port = port,
                username = "user",
                password = "pass",
                remotePath = "/CrateBackup",
                useTls = false,
                remoteFileName = "sample.cbak",
                localOutputPath = resumeFile.absolutePath,
                resumeStatePath = downResume.absolutePath,
                cancelFlagPath = cancelFlag.absolutePath,
                callback = noopCallback
            )
            assertTrue(resumeRes.ok)
            assertEquals(splitOffset.toLong(), resumeRes.resumedFromOffset)
            assertEquals(1, rangeHitCount.get())
            assertArrayEquals(payload, resumeFile.readBytes())
            assertFalse(downResume.exists())

            // 5. 取消标志拦截测试
            cancelFlag.writeText("1", Charsets.UTF_8)
            val cancelRes = client.download(
                host = "127.0.0.1",
                port = port,
                username = "user",
                password = "pass",
                remotePath = "/CrateBackup",
                useTls = false,
                remoteFileName = "sample.cbak",
                localOutputPath = File(tempFolder.root, "cancelled.cbak").absolutePath,
                resumeStatePath = downResume.absolutePath,
                cancelFlagPath = cancelFlag.absolutePath,
                callback = noopCallback
            )
            assertFalse(cancelRes.ok)
            assertTrue(cancelRes.cancelled)
        } finally {
            server.stop(0)
        }
    }

    /**
     * 验证上传过程中途取消时，即便 `FixedLengthOutputStream.close()` 抛出异常仍保留 `cancelled = true`。
     * 防止回归：取消上传被误报告为普通网络失败。
     */
    @Test
    fun midStreamUploadCancelPreservesCancelledFlag() {
        val largeFile = File(tempFolder.root, "large.cbak").apply {
            writeBytes(ByteArray(2 * 1024 * 1024) { (it % 199).toByte() })
        }
        val resumeFile = File(tempFolder.root, "mid-up.resume.json")
        val cancelFlag = File(tempFolder.root, "mid-up.cancel")
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 3_000
        }
        val port = server.localPort
        val worker = thread(isDaemon = true) {
            runCatching {
                server.accept().use { sock ->
                    sock.receiveBufferSize = 4_096
                    sock.soTimeout = 3_000
                    val input = sock.getInputStream()
                    // 按字节读取请求头直到 CRLFCRLF，避免 BufferedReader 预读请求体。
                    var matched = 0
                    while (true) {
                        val b = input.read()
                        if (b == -1) return@use
                        matched = when {
                            matched == 0 && b == '\r'.code -> 1
                            matched == 1 && b == '\n'.code -> 2
                            matched == 2 && b == '\r'.code -> 3
                            matched == 3 && b == '\n'.code -> 4
                            b == '\r'.code -> 1
                            else -> 0
                        }
                        if (matched == 4) break
                    }
                    // 刚收完请求头即写入取消标志，并慢速抽干少量数据以确保客户端在下一分片处检测到取消。
                    cancelFlag.writeText("1", Charsets.UTF_8)
                    val drain = ByteArray(16 * 1024)
                    repeat(64) {
                        val n = input.read(drain)
                        if (n <= 0) return@use
                        Thread.sleep(15L)
                    }
                }
            }
        }
        try {
            val client = WebDavTlsClient(
                connectTimeoutMs = 3_000,
                readTimeoutMs = 3_000,
                digestFileProvider = { _, _ -> "mock-blake3" }
            )
            val result = client.upload(
                host = "127.0.0.1",
                port = port,
                username = "user",
                password = "pass",
                remotePath = "/",
                useTls = false,
                localFilePath = largeFile.absolutePath,
                remoteFileName = "large.cbak",
                resumeStatePath = resumeFile.absolutePath,
                cancelFlagPath = cancelFlag.absolutePath,
                callback = object : BackupProgressCallback {
                    override fun onProgress(
                        chunkIndex: Int,
                        totalChunks: Int,
                        bytesProcessed: Long,
                        totalBytes: Long,
                        speedBytesPerSec: Long
                    ) = Unit
                }
            )
            assertFalse(result.ok)
            assertTrue(result.cancelled)
            assertTrue(resumeFile.exists())
        } finally {
            server.close()
            worker.join(2_000L)
        }
    }

    /**
     * 验证下载遇到错位 `Content-Range` 或截断响应体时拒绝完成并保留原有目标文件。
     * 防止回归：残缺或错位数据覆盖已有的完整本地归档。
     */
    @Test
    fun downloadRejectsMismatchedRangeAndTruncatedBodyAndPreservesExistingTarget() {
        val fullData = ByteArray(1024) { (it % 251).toByte() }
        val mode = AtomicInteger(0) // 0=错位206, 1=缺头206, 2=截断200(Content-Length), 3=截断200(chunked)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 3_000
        }
        val port = server.localPort
        val worker = thread(isDaemon = true) {
            repeat(8) {
                runCatching {
                    server.accept().use { sock ->
                        sock.soTimeout = 2_000
                        val req = buildString {
                            val reader = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                            while (true) {
                                val line = reader.readLine() ?: break
                                append(line).append('\n')
                                if (line.isEmpty()) break
                            }
                        }
                        val out = sock.getOutputStream()
                        if (req.startsWith("HEAD ")) {
                            val headers = "HTTP/1.1 200 OK\r\nContent-Length: ${fullData.size}\r\nConnection: close\r\n\r\n"
                            out.write(headers.toByteArray(Charsets.UTF_8))
                            out.flush()
                        } else {
                            when (mode.get()) {
                                0 -> {
                                    val headers = "HTTP/1.1 206 Partial Content\r\n" +
                                        "Content-Range: bytes 0-1023/${fullData.size}\r\n" +
                                        "Content-Length: ${fullData.size}\r\nConnection: close\r\n\r\n"
                                    out.write(headers.toByteArray(Charsets.UTF_8))
                                    out.write(fullData)
                                }
                                1 -> {
                                    val headers = "HTTP/1.1 206 Partial Content\r\n" +
                                        "Content-Length: 512\r\nConnection: close\r\n\r\n"
                                    out.write(headers.toByteArray(Charsets.UTF_8))
                                    out.write(fullData, 512, 512)
                                }
                                2 -> {
                                    val headers = "HTTP/1.1 200 OK\r\n" +
                                        "Content-Length: ${fullData.size}\r\nConnection: close\r\n\r\n"
                                    out.write(headers.toByteArray(Charsets.UTF_8))
                                    out.write(fullData, 0, 200)
                                }
                                else -> {
                                    val headers = "HTTP/1.1 200 OK\r\n" +
                                        "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\nc8\r\n"
                                    out.write(headers.toByteArray(Charsets.UTF_8))
                                    out.write(fullData, 0, 200)
                                    out.write("\r\n0\r\n\r\n".toByteArray(Charsets.UTF_8))
                                }
                            }
                            out.flush()
                        }
                    }
                }
            }
        }
        try {
            val client = WebDavTlsClient(
                connectTimeoutMs = 3_000,
                readTimeoutMs = 3_000,
                digestFileProvider = { _, _ -> "mock-blake3" }
            )
            val noop = object : BackupProgressCallback {
                override fun onProgress(
                    chunkIndex: Int,
                    totalChunks: Int,
                    bytesProcessed: Long,
                    totalBytes: Long,
                    speedBytesPerSec: Long
                ) = Unit
            }
            val originalContent = "keep-original-archive".toByteArray(Charsets.UTF_8)
            val outFile = File(tempFolder.root, "target.cbak").apply { writeBytes(originalContent) }
            val tmpFile = File("${outFile.absolutePath}.tmp").apply { writeBytes(fullData.copyOfRange(0, 512)) }
            val resumeFile = File(tempFolder.root, "bad-range.resume.json").apply {
                writeText(
                    """{"transferId":"webdav:down:127.0.0.1:/CrateBackup/file.cbak","fileSize":${fullData.size},"offsetBytes":512}""",
                    Charsets.UTF_8
                )
            }
            val cancelFlag = File(tempFolder.root, "none.cancel")

            mode.set(0)
            val mismatchRes = client.download(
                "127.0.0.1", port, "u", "p", "/CrateBackup", false,
                "file.cbak", outFile.absolutePath, resumeFile.absolutePath, cancelFlag.absolutePath, noop
            )
            assertFalse(mismatchRes.ok)
            assertTrue("actual=${mismatchRes.error}", mismatchRes.error.orEmpty().contains("起始偏移不匹配"))
            assertArrayEquals(originalContent, outFile.readBytes())

            mode.set(1)
            val missingHeaderRes = client.download(
                "127.0.0.1", port, "u", "p", "/CrateBackup", false,
                "file.cbak", outFile.absolutePath, resumeFile.absolutePath, cancelFlag.absolutePath, noop
            )
            assertFalse(missingHeaderRes.ok)
            assertTrue("actual=${missingHeaderRes.error}", missingHeaderRes.error.orEmpty().contains("Content-Range"))
            assertArrayEquals(originalContent, outFile.readBytes())

            mode.set(2)
            tmpFile.delete()
            resumeFile.delete()
            val truncatedRes = client.download(
                "127.0.0.1", port, "u", "p", "/CrateBackup", false,
                "file.cbak", outFile.absolutePath, resumeFile.absolutePath, cancelFlag.absolutePath, noop
            )
            assertFalse(truncatedRes.ok)
            // OpenJDK 25 的 MeteredStream 在提前 EOF 时抛 Premature EOF；OpenJDK 21/Android 返回 -1 并触发长度校验。
            val truncatedErr = truncatedRes.error.orEmpty()
            assertTrue(
                "actual=$truncatedErr",
                truncatedErr.contains("200/${fullData.size}") || truncatedErr.contains("Premature EOF", ignoreCase = true)
            )
            assertArrayEquals(originalContent, outFile.readBytes())
            assertTrue(resumeFile.exists())

            mode.set(3)
            tmpFile.delete()
            resumeFile.delete()
            val chunkedTruncatedRes = client.download(
                "127.0.0.1", port, "u", "p", "/CrateBackup", false,
                "file.cbak", outFile.absolutePath, resumeFile.absolutePath, cancelFlag.absolutePath, noop
            )
            assertFalse(chunkedTruncatedRes.ok)
            assertTrue(
                "actual=${chunkedTruncatedRes.error}",
                chunkedTruncatedRes.error.orEmpty().contains("200/${fullData.size}")
            )
            assertArrayEquals(originalContent, outFile.readBytes())
            assertTrue(resumeFile.exists())
        } finally {
            server.close()
            worker.join(2_000L)
        }
    }

    /**
     * 验证 `listDirectory` 遇到超限 `Content-Length` 或分块长度时快速失败而不发生截断或 OOM。
     * 防止回归：`Long.toInt()` 截断或无界读取导致客户端崩溃。
     */
    @Test
    fun listDirectoryRejectsOversizedControlResponses() {
        val responses = listOf(
            "HTTP/1.1 207 Multi-Status\r\nContent-Length: 99999999999\r\nConnection: close\r\n\r\n",
            "HTTP/1.1 207 Multi-Status\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n1000001\r\n"
        )
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 3_000
        }
        val port = server.localPort
        val worker = thread(isDaemon = true) {
            for (resp in responses) {
                runCatching {
                    server.accept().use { sock ->
                        val reader = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                        sock.getOutputStream().flush()
                    }
                }
            }
        }
        try {
            val client = WebDavTlsClient(connectTimeoutMs = 3_000, readTimeoutMs = 3_000)
            val hugeLenRes = client.listDirectory("127.0.0.1", port, "", "", "/CrateBackup", useTls = false)
            assertFalse(hugeLenRes.ok)

            val hugeChunkRes = client.listDirectory("127.0.0.1", port, "", "", "/CrateBackup", useTls = false)
            assertFalse(hugeChunkRes.ok)
        } finally {
            server.close()
            worker.join(2_000L)
        }
    }

    /**
     * 断言代码块抛出 [IOException]，用于精简测试边界校验代码。
     *
     * @param block 待执行的断言代码块。
     */
    private fun assertThrowsIo(block: () -> Unit) {
        var thrown = false
        try {
            block()
        } catch (_: IOException) {
            thrown = true
        }
        assertTrue("期望抛出 IOException", thrown)
    }
}
