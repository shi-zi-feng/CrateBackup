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
}
