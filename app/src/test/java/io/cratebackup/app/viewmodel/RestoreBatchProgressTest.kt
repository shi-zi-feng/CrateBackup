package io.cratebackup.app.viewmodel

import io.cratebackup.app.data.RestoreOutcome
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.domain.RestoreStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证批量恢复汇总能区分真正完成、等待安装器确认和附属内容未完成的项目。
 *
 * 防止系统安装界面刚打开就计为安装成功，也防止数据已恢复但权限失败被合并成无提示的完整成功。
 */
class RestoreBatchProgressTest {

    /**
     * 验证安装器已打开的归档进入待确认计数，不累加为已恢复字节或成功归档。
     *
     * 防止用户取消系统安装后批次仍显示全部恢复完成。
     * @return 无；状态和计数不符合移交契约时由 JUnit 报告。
     */
    @Test
    fun finish_keepsInstallerHandoffPendingInsteadOfCountingItAsSuccess() {
        val first = archive("completed", 100L)
        val second = archive("installer", 200L)
        val progress = RestoreBatchProgress(listOf(first, second)) { }

        progress.start()
        progress.update(first, 0.5f, "正在恢复第一项")
        progress.complete(first, RestoreOutcome(success = true, message = "数据已恢复"))
        progress.update(second, 0.5f, "正在打开系统安装器")
        progress.complete(
            second,
            RestoreOutcome(
                success = true,
                message = "系统安装器已打开，等待用户确认",
                awaitingInstaller = true
            )
        )

        val result = progress.finish(error = null)

        assertEquals(RestoreStage.WAITING_FOR_INSTALLER, result.stage)
        assertEquals(setOf(first.id), result.completedIds)
        assertFalse(second.id in result.completedIds)
        assertEquals(setOf(second.id), result.awaitingInstallerIds.keys)
        assertEquals(0, result.failedIds.size)
        assertEquals(first.archiveSizeBytes, result.bytesRestored)
        assertEquals(2, result.currentIndex)
        assertTrue(result.message.contains("等待系统安装确认"))
    }

    /**
     * 验证系统安装器返回取消或失败后归档进入失败集合，不增加成功数与已恢复字节。
     *
     * 防止 Activity Result 的非成功状态沿用“已打开安装器”的旧行为，重新误报完整恢复。
     * @return 无；成功集合、失败集合或字节统计错误时由 JUnit 报告。
     */
    @Test
    fun finish_countsUnconfirmedInstallerResultAsFailure() {
        val record = archive("installer_cancelled", 200L)
        val progress = RestoreBatchProgress(listOf(record)) { }

        progress.start()
        progress.update(record, 0.9f, "等待系统安装器确认")
        progress.complete(
            record,
            RestoreOutcome(success = false, message = "系统 APK 安装未完成，可能已取消或安装失败")
        )

        val result = progress.finish(error = null)

        assertEquals(RestoreStage.FAILED, result.stage)
        assertTrue(result.completedIds.isEmpty())
        assertEquals(setOf(record.id), result.failedIds.keys)
        assertEquals(0L, result.bytesRestored)
        assertTrue(result.message.contains("安装未完成"))
    }

    /**
     * 验证数据恢复成功但 APK 或权限部分失败时进入部分完成状态并保留告警。
     *
     * 防止旧归档缺少实际 APK 或 `pm grant` 失败时仍显示没有任何提示的全量成功。
     * @return 无；告警丢失或阶段错误时由 JUnit 报告。
     */
    @Test
    fun finish_preservesWarningsForPartiallyRestoredRootArchive() {
        val record = archive("root", 300L)
        val progress = RestoreBatchProgress(listOf(record)) { }

        progress.start()
        progress.update(record, 0.7f, "正在恢复应用数据")
        progress.complete(
            record,
            RestoreOutcome(
                success = true,
                message = "数据范围：ce；APK 已安装；1 项运行时权限未恢复",
                warningMessage = "1 项运行时权限未恢复"
            )
        )

        val result = progress.finish(error = null)

        assertEquals(RestoreStage.PARTIAL, result.stage)
        assertEquals(setOf(record.id), result.completedIds)
        assertEquals("1 项运行时权限未恢复", result.warningIds[record.id])
        assertTrue(result.message.contains("1 项运行时权限未恢复"))
    }

    /**
     * 构造最小应用归档记录，避免测试依赖目录、设备或 APK 文件。
     * @param id 用于匹配批次结果的唯一归档标识。
     * @param size 本测试使用的归档大小权重。
     * @return 用于状态机测试的 Root 应用归档。
     */
    private fun archive(id: String, size: Long): ArchiveRecord = ArchiveRecord(
        id = id,
        packageName = "com.example.$id",
        appName = id,
        versionName = "1",
        backupMode = BackupMode.ROOT,
        archivePath = "/$id.crate",
        archiveSizeBytes = size,
        blake3Hash = "hash-$id",
        encrypted = false,
        createdAtEpochMs = 1L,
        compressionLevel = CompressionLevel.BALANCED
    )
}
