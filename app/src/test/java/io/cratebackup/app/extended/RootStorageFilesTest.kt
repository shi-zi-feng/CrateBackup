package io.cratebackup.app.extended

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证 [RootStorageFiles] 回传路径过滤、状态行解析、部分恢复计数提取与 stderr 收敛逻辑。
 */
class RootStorageFilesTest {

    /**
     * 验证回传路径列表仅保留安全相对路径，拒绝 `..`、`.`、反斜杠、空字符、绝对路径与非字符串元素。
     *
     * 回归风险：异常或恶意回传路径在拼接后触发意外目录扫描。
     */
    @Test
    fun filterSafeReturnedPaths_rejectsUnsafeSegmentsAndNonStrings() {
        val raw = JSONArray()
            .put("Documents/工作.pdf")
            .put("单文件.txt")
            .put("../secret.txt")
            .put("a/./b.txt")
            .put("/abs/a.txt")
            .put("dir\\file.txt")
            .put("dir/a\u0000.txt")
            .put("")
            .put(JSONObject.NULL)
            .put(123)

        assertEquals(
            listOf("Documents/工作.pdf", "单文件.txt"),
            RootStorageFiles.filterSafeReturnedPaths(raw)
        )
    }

    /**
     * 验证结果解析器提取最后一条 `@@RESULT:` 状态行，并对缺失或损坏 JSON 返回 `null`。
     *
     * 回归风险：前序日志污染或输出截断导致抛出未受控的 `JSONException`。
     */
    @Test
    fun parseResultStatus_readsLastValidResultLine() {
        val stdout = listOf(
            "log line",
            """@@RESULT:{"ok":false,"cancelled":true}""",
            """@@RESULT:{"ok":true,"restored":2,"skipped":1,"failed":0}"""
        ).joinToString("\n")
        val parsed = RootStorageFiles.parseResultStatus(stdout)
        assertNotNull(parsed)
        assertTrue(parsed!!.getBoolean("ok"))
        assertEquals(2, parsed.getInt("restored"))

        assertNull(RootStorageFiles.parseResultStatus("no marker"))
        assertNull(RootStorageFiles.parseResultStatus("@@RESULT:{broken"))
    }

    /**
     * 验证部分恢复计数提取对缺失字段返回 `null`，并将负值钳位为 `0`。
     *
     * 回归风险：失败响应携带部分恢复进度时被丢失或出现负计数。
     */
    @Test
    fun extractPartialCounts_extractsAndClampsCounts() {
        assertNull(RootStorageFiles.extractPartialCounts(JSONObject("""{"ok":false,"error":"io"}""")))
        val counts = RootStorageFiles.extractPartialCounts(
            JSONObject("""{"ok":false,"restored":3,"skipped":-1,"failed":2}""")
        )
        assertEquals(UserFileBackup.RestoreCounts(restored = 3, skipped = 0, failed = 2), counts)
    }

    /**
     * 验证 `sanitizeStderr` 仅提取首个非空行并截断至 160 字符，避免长错误日志污染提示。
     *
     * 回归风险：多行异常堆栈直接透出给用户提示文案。
     */
    @Test
    fun sanitizeStderr_returnsTrimmedBoundedFirstLine() {
        val raw = "\n   \n  " + "x".repeat(220) + "\nsecond line"
        val sanitized = RootStorageFiles.sanitizeStderr(raw)
        assertEquals(160, sanitized.length)
        assertTrue(sanitized.all { it == 'x' })
        assertEquals("", RootStorageFiles.sanitizeStderr(" \n\t "))
    }
}
