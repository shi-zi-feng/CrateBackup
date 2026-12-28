package io.cratebackup.app

import io.cratebackup.app.nativebridge.RustJsonResultParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RustJsonResultParser] 单元测试。
 *
 * 验证 Rust JNI 返回的成功、失败、取消、篡改校验及畸形 JSON 降级解析逻辑，
 * 防止底层响应格式变更或字段缺失导致 Kotlin 端解析崩溃。
 */
class RustJsonParserTest {

    /**
     * 验证正常打包成功 JSON 能准确提取路径、体积、BLAKE3 摘要、加密标志与耗时。
     */
    @Test
    fun parseCreateBackup_validSuccessJson_parsesAllFields() {
        val raw = """
            {
              "ok": true,
              "archivePath": "/sdcard/CrateBackups/demo.cbak",
              "archiveSize": 204800,
              "blake3": "abcdef0123456789",
              "encrypted": true,
              "filesCount": 12,
              "elapsedMs": 420
            }
        """.trimIndent()

        val result = RustJsonResultParser.parseCreateBackup(raw)
        assertTrue(result.ok)
        assertFalse(result.cancelled)
        assertEquals("/sdcard/CrateBackups/demo.cbak", result.archivePath)
        assertEquals(204800L, result.archiveSize)
        assertEquals("abcdef0123456789", result.blake3)
        assertTrue(result.encrypted)
        assertEquals(12, result.filesCount)
        assertEquals(420L, result.elapsedMs)
        assertNull(result.error)
    }

    /**
     * 验证用户取消打包时的 JSON 响应能够正确标记 `cancelled = true`。
     */
    @Test
    fun parseCreateBackup_cancelledJson_setsCancelledFlag() {
        val raw = """{"ok":false,"cancelled":true,"error":"cancelled"}"""
        val result = RustJsonResultParser.parseCreateBackup(raw)
        assertFalse(result.ok)
        assertTrue(result.cancelled)
        assertEquals("cancelled", result.error)
    }

    /**
     * 验证损坏的 JSON 文本不会抛出异常，而是安全降级为带错误说明的失败对象。
     */
    @Test
    fun parseCreateBackup_malformedJson_degradesSafely() {
        val result = RustJsonResultParser.parseCreateBackup("{not-json")
        assertFalse(result.ok)
        assertTrue(result.error?.contains("解析打包结果 JSON 失败") == true)
    }

    /**
     * 验证归档校验通过与校验失败（篡改/口令错误）两种响应的准确解析。
     */
    @Test
    fun parseVerifyArchive_validAndInvalidResponses_parseCorrectly() {
        val validRaw = """
            {
              "ok": true,
              "valid": true,
              "actualBlake3": "1234abcd",
              "manifestJson": "{\"packageName\":\"io.demo\"}",
              "encrypted": false
            }
        """.trimIndent()
        val valid = RustJsonResultParser.parseVerifyArchive(validRaw)
        assertTrue(valid.ok)
        assertTrue(valid.valid)
        assertEquals("1234abcd", valid.actualBlake3)
        assertFalse(valid.encrypted)
        assertTrue(valid.manifestJson?.contains("io.demo") == true)

        val invalidRaw = """{"ok":false,"valid":false,"error":"BLAKE3 mismatch"}"""
        val invalid = RustJsonResultParser.parseVerifyArchive(invalidRaw)
        assertFalse(invalid.ok)
        assertFalse(invalid.valid)
        assertEquals("BLAKE3 mismatch", invalid.error)
    }

    /**
     * 验证归档还原成功 JSON 的文件数、字节数与清单字段解析。
     */
    @Test
    fun parseRestoreBackup_successJson_parsesCounts() {
        val raw = """
            {
              "ok": true,
              "filesRestored": 8,
              "bytesRestored": 65536,
              "manifestJson": "{\"packageName\":\"io.demo\"}",
              "elapsedMs": 150
            }
        """.trimIndent()
        val result = RustJsonResultParser.parseRestoreBackup(raw)
        assertTrue(result.ok)
        assertEquals(8, result.filesRestored)
        assertEquals(65536L, result.bytesRestored)
        assertEquals(150L, result.elapsedMs)
        assertNull(result.error)
    }

    /**
     * 验证增量打包、增量链还原、FTP 测试/传输、局域网发现/接收以及 4 套件性能压测 JSON 解析。
     */
    @Test
    fun parseIncrementalFtpLanAndBenchmarkResponses_parseAllFields() {
        val incRaw = """
            {
              "ok": true,
              "archivePath": "/data/inc1.cbak",
              "archiveSize": 4096,
              "blake3": "inc_hash",
              "encrypted": false,
              "filesCount": 3,
              "skippedFiles": 97,
              "totalScannedFiles": 100,
              "savedBytes": 5000000,
              "elapsedMs": 80,
              "avgSpeedBytesPerSec": 12000000,
              "isIncremental": true
            }
        """.trimIndent()
        val inc = RustJsonResultParser.parseIncrementalBackup(incRaw)
        assertTrue(inc.ok)
        assertTrue(inc.isIncremental)
        assertEquals(97, inc.skippedFiles)
        assertEquals(5_000_000L, inc.savedBytes)

        val ftpTest = RustJsonResultParser.parseFtpTest(
            """{"ok":true,"latencyMs":12,"serverBanner":"220 CrateFTP Ready"}"""
        )
        assertTrue(ftpTest.ok)
        assertEquals(12L, ftpTest.latencyMs)
        assertTrue(ftpTest.serverBanner.contains("CrateFTP"))

        val transfer = RustJsonResultParser.parseTransferStats(
            """{"ok":true,"bytesTransferred":1048576,"elapsedMs":10,"avgSpeedBytesPerSec":104857600,"blake3":"abc","peerAck":true}"""
        )
        assertTrue(transfer.ok)
        assertTrue(transfer.peerAck)
        assertEquals(1_048_576L, transfer.bytesTransferred)

        val peers = RustJsonResultParser.parseLanDiscoverUdp(
            """{"ok":true,"peers":[{"deviceName":"Pixel 9","host":"192.168.1.20","tcpPort":45872,"protocol":1}]}"""
        )
        assertEquals(1, peers.size)
        assertEquals("Pixel 9", peers.first().deviceName)
        assertEquals("UDP", peers.first().source)

        val bench = RustJsonResultParser.parseBenchmarkReport(
            """
            {
              "ok": true,
              "scale": "quick",
              "totalElapsedMs": 450,
              "results": [
                {
                  "suite": "incremental",
                  "workload": "small_files",
                  "filesCount": 500,
                  "totalBytes": 8000000,
                  "outputBytes": 400000,
                  "elapsedMs": 95,
                  "throughputMBps": 84.2,
                  "compressionRatio": 0.05,
                  "skippedFiles": 475,
                  "blake3Verified": true
                }
              ]
            }
            """.trimIndent()
        )
        assertTrue(bench.ok)
        assertEquals(1, bench.results.size)
        assertEquals("incremental", bench.results.first().suite)
        assertEquals(475, bench.results.first().skippedFiles)
        assertTrue(bench.results.first().blake3Verified)
    }

    /**
     * 验证 FastCDC 快照、块清理、归档浏览、提取及云端传输响应，防止将快照 ID 当作清单摘要。
     */
    @Test
    fun parseCdcBrowserAndCloudResponses_parseAllFields() {
        val cdcSnap = RustJsonResultParser.parseCdcSnapshot(
            """
            {
              "ok": true,
              "snapshotPath": "/data/cdc_vault/snapshots/s1.json",
              "snapshotId": "snap_001",
              "snapshotBlake3": "snapshot_digest",
              "totalLogicalBytes": 10485760,
              "newChunkBytes": 1048576,
              "dedupSavedBytes": 9437184,
              "reusedChunks": 9,
              "newChunks": 1,
              "elapsedMs": 120,
              "avgSpeedBytesPerSec": 87381333
            }
            """.trimIndent()
        )
        assertTrue(cdcSnap.ok)
        assertEquals("snap_001", cdcSnap.snapshotId)
        assertEquals("snapshot_digest", cdcSnap.snapshotBlake3)
        assertEquals("", RustJsonResultParser.parseCdcSnapshot("""{"ok":true,"snapshotId":"snap_old"}""").snapshotBlake3)
        assertEquals(9, cdcSnap.reusedChunks)
        assertEquals(9_437_184L, cdcSnap.dedupSavedBytes)

        val prune = RustJsonResultParser.parseCdcPrune(
            """{"ok":true,"deletedChunks":4,"reclaimedBytes":2097152,"remainingChunks":12}"""
        )
        assertTrue(prune.ok)
        assertEquals(4, prune.deletedChunks)
        assertEquals(2_097_152L, prune.reclaimedBytes)

        val list = RustJsonResultParser.parseArchiveListEntries(
            """{"ok":true,"entries":[{"path":"manifest.json","size":512,"isDir":false},{"path":"data_ce/db.sqlite","size":8192,"isDir":false}]}"""
        )
        assertTrue(list.ok)
        assertEquals(2, list.entries.size)
        assertEquals("data_ce/db.sqlite", list.entries[1].path)

        val extract = RustJsonResultParser.parseExtractFile(
            """{"ok":true,"outputPath":"/sdcard/Download/db.sqlite","bytesExtracted":8192}"""
        )
        assertTrue(extract.ok)
        assertEquals(8192L, extract.bytesExtracted)

        val cloudTest = RustJsonResultParser.parseCloudTest(
            """{"ok":true,"latencyMs":18,"serverBanner":"WebDAV OK"}"""
        )
        assertTrue(cloudTest.ok)
        assertEquals(18L, cloudTest.latencyMs)

        val cloudTransfer = RustJsonResultParser.parseCloudTransfer(
            """{"ok":true,"bytesTransferred":5242880,"resumedFromOffset":1048576,"elapsedMs":50,"avgSpeedBytesPerSec":104857600,"blake3":"deadbeef"}"""
        )
        assertTrue(cloudTransfer.ok)
        assertEquals(1_048_576L, cloudTransfer.resumedFromOffset)
        assertEquals("deadbeef", cloudTransfer.blake3)
    }

    /**
     * 验证 Rust 应用数据体积聚合接口 JSON 解析，确保 64 位超大字节数（>30GB）与多源命中计数不丢失。
     */
    @Test
    fun parseAppDataStatsAggregate_parses64BitSizesAndSourceMetrics() {
        val raw = """
            {
              "ok": true,
              "elapsed_ms": 2,
              "total_apps": 2,
              "storage_stats_hits": 1,
              "diskstats_cache_hits": 1,
              "du_fallback_hits": 0,
              "rust_walk_hits": 0,
              "diskstats_query_time": 1796841941438,
              "items": [
                {
                  "app_key": "0:com.tencent.mm",
                  "app_bytes": 1057863680,
                  "data_bytes": 27720000000,
                  "cache_bytes": 901865472,
                  "net_data_bytes": 26818134528,
                  "source": "storage_stats_manager"
                },
                {
                  "app_key": "0:com.example.cached",
                  "app_bytes": 50000000,
                  "data_bytes": 35000000000,
                  "cache_bytes": 1000000000,
                  "net_data_bytes": 34000000000,
                  "source": "diskstats_cache"
                }
              ],
              "error": null
            }
        """.trimIndent()

        val parsed = RustJsonResultParser.parseAppDataStatsAggregate(raw)
        assertTrue(parsed.ok)
        assertEquals(2L, parsed.elapsedMs)
        assertEquals(2, parsed.totalApps)
        assertEquals(1, parsed.storageStatsHits)
        assertEquals(1, parsed.diskstatsCacheHits)
        assertEquals(1796841941438L, parsed.diskstatsQueryTime)
        assertEquals(27_720_000_000L, parsed.items["0:com.tencent.mm"]?.dataBytes)
        assertEquals("storage_stats_manager", parsed.items["0:com.tencent.mm"]?.source)
        assertEquals(35_000_000_000L, parsed.items["0:com.example.cached"]?.dataBytes)
        assertNull(parsed.error)

        val broken = RustJsonResultParser.parseAppDataStatsAggregate("{broken")
        assertFalse(broken.ok)
        assertTrue(broken.error?.contains("解析应用统计结果 JSON 失败") == true)
    }
}
