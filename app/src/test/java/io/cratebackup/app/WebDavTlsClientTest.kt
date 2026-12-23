package io.cratebackup.app

import com.sun.net.httpserver.HttpServer
import io.cratebackup.app.data.WebDavEndpoint
import io.cratebackup.app.data.WebDavTlsClient
import io.cratebackup.app.data.WebDavTlsErrorFormatter
import io.cratebackup.app.nativebridge.BackupProgressCallback
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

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
}
