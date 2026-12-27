package io.cratebackup.app.extended

import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.CancellationException

/**
 * 验证短信归档解析、消息类型降级、重复保护及单条 Provider 失败隔离。
 */
class SmsRestoreSupportTest {

    /**
     * 验证历史 SMS JSON 的收件箱、发件箱和草稿记录能保留类型，损坏行被单独计为失败。
     *
     * 回归风险：若类型字段丢失或损坏项导致整份短信归档中止，用户会再次遇到整批无法恢复。
     */
    @Test
    fun parseArchive_keepsSupportedTypesAndCountsInvalidRows() {
        val plan = SmsRestoreSupport.parseArchive(
            """{"items":[
                {"address":"10086","body":"到账","date":1234,"type":1,"read":0},
                {"address":"10010","body":"已发送","date":2345,"type":2,"read":1},
                {"address":"","body":"未发出的草稿","date":3456,"type":3,"read":1},
                {"address":"","body":"","date":4567,"type":1},
                null,
                {"address":"10000","body":"未知类型","date":5678,"type":99}
            ]}"""
        )

        assertEquals(6, plan.totalCount)
        assertEquals(2, plan.invalidCount)
        assertEquals(4, plan.records.size)
        assertEquals(listOf(1, 2, 3, 1), plan.records.map { it.messageType })
        assertTrue(plan.records.first().isRead.not())
    }

    /**
     * 验证目标设备已有记录和同一归档内重复记录只写入一次。
     *
     * 回归风险：重复恢复同一备份会不断复制相同短信，或者 Provider 插入后未及时更新去重集合。
     */
    @Test
    fun writeDistinctRecords_skipsExistingAndArchiveDuplicates() {
        val existing = SmsRestoreRecord("10086", "旧短信", 100L, 1, true)
        val newRecord = SmsRestoreRecord("10010", "新短信", 200L, 2, false)
        val inserted = ArrayList<SmsRestoreIdentity>()

        val result = SmsRestoreSupport.writeDistinctRecords(
            records = listOf(existing, newRecord, newRecord),
            existingIdentities = setOf(existing.identity())
        ) { record ->
            inserted += record.identity()
            true
        }

        assertEquals(listOf(newRecord.identity()), inserted)
        assertEquals(1, result.insertedCount)
        assertEquals(2, result.duplicateCount)
        assertEquals(0, result.failedCount)
    }

    /**
     * 验证某条 Provider 写入失败不会阻断后续短信，且失败不会被错误标成已去重。
     *
     * 回归风险：单条坏记录中止整份恢复，或失败项被当作已存在而无法在下次恢复时重试。
     */
    @Test
    fun writeDistinctRecords_continuesAfterProviderFailure() {
        val first = SmsRestoreRecord("10086", "失败项", 100L, 1, false)
        val second = SmsRestoreRecord("10010", "成功项", 200L, 1, false)
        val attempts = ArrayList<SmsRestoreIdentity>()

        val result = SmsRestoreSupport.writeDistinctRecords(
            records = listOf(first, second),
            existingIdentities = emptySet()
        ) { record ->
            attempts += record.identity()
            record == second
        }

        assertEquals(listOf(first.identity(), second.identity()), attempts)
        assertEquals(1, result.insertedCount)
        assertEquals(0, result.duplicateCount)
        assertEquals(1, result.failedCount)
    }

    /**
     * 验证恢复任务取消异常必须向上传播，避免取消后继续遍历并写入剩余短信。
     *
     * 回归风险：同步 Provider 写入回调触发取消时被误计为普通单条失败，导致后台恢复无法及时停止。
     */
    @Test
    fun writeDistinctRecords_propagatesCancellation() {
        val record = SmsRestoreRecord("10086", "测试记录", 100L, 1, false)

        assertThrows(CancellationException::class.java) {
            SmsRestoreSupport.writeDistinctRecords(
                records = listOf(record),
                existingIdentities = emptySet()
            ) { throw CancellationException("cancelled") }
        }
    }

    /**
     * 验证不含 `items` 数组的整体损坏归档必须失败，避免空数组误报短信恢复成功。
     *
     * 回归风险：归档格式损坏或选错文件时被当作空短信备份而静默成功。
     */
    @Test
    fun parseArchive_rejectsMissingItemsArray() {
        assertThrows(JSONException::class.java) {
            SmsRestoreSupport.parseArchive("""{"type":"SMS"}""")
        }
    }
}
