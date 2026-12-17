package io.cratebackup.app.data

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 验证 SAF 归档缓存的文件名限制、完整性检查与原子替换行为。
 * 测试只读写临时目录，不访问设备授权目录，也不启动后台任务。
 */
class SafArchiveImportSupportTest {

    /**
     * 提供相互隔离的缓存目录，避免测试读写用户文件。
     *
     * @return 每个测试方法独立使用的 JUnit 临时目录规则。
     */
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /**
     * 确认有效归档通过输入流完整复制到应用缓存，防止大文件流式复制被截断。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun copyArchive_copiesCompleteArchive() {
        val directory = temporaryFolder.newFolder("imports")
        val payload = ByteArray(150_000) { index -> (index % 251).toByte() }

        val result = SafArchiveImportSupport.copyArchive(
            name = "phone-backup.cbak",
            expectedSizeBytes = payload.size.toLong(),
            destinationDirectory = directory
        ) {
            ByteArrayInputStream(payload)
        }

        assertNotNull(result)
        assertArrayEquals(payload, result!!.readBytes())
        assertEquals(listOf("phone-backup.cbak"), directory.list()?.toList())
    }

    /**
     * 确认文件长度不匹配时丢弃临时副本并保留上一份完整缓存，防止损坏输入覆盖有效归档。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun copyArchive_rejectsTruncatedInputAndKeepsPreviousFile() {
        val directory = temporaryFolder.newFolder("imports")
        val destination = File(directory, "phone-backup.cbak").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }

        val result = SafArchiveImportSupport.copyArchive(
            name = destination.name,
            expectedSizeBytes = 5,
            destinationDirectory = directory
        ) {
            ByteArrayInputStream(byteArrayOf(9, 8, 7))
        }

        assertNull(result)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), destination.readBytes())
        assertEquals(listOf(destination.name), directory.list()?.toList())
    }

    /**
     * 确认 SAF 文档名不能通过路径分隔符越出授权缓存目录。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun copyArchive_rejectsPathTraversalAndDoesNotOpenInput() {
        val directory = temporaryFolder.newFolder("imports")
        var opened = false

        val result = SafArchiveImportSupport.copyArchive(
            name = "../outside.cbak",
            expectedSizeBytes = 1,
            destinationDirectory = directory
        ) {
            opened = true
            ByteArrayInputStream(byteArrayOf(1))
        }

        assertNull(result)
        assertTrue(!opened)
        assertEquals(0, directory.list()?.size)
    }

    /**
     * 确认相同长度的已缓存归档避免重复读取 SAF 源，防止每次刷新都复制大型备份。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun copyArchive_reusesExistingSameSizeFile() {
        val directory = temporaryFolder.newFolder("imports")
        val existing = File(directory, "phone-backup.cbak").apply {
            writeBytes(byteArrayOf(4, 5, 6))
        }
        var opened = false

        val result = SafArchiveImportSupport.copyArchive(
            name = existing.name,
            expectedSizeBytes = existing.length(),
            destinationDirectory = directory
        ) {
            opened = true
            ByteArrayInputStream(byteArrayOf(1, 2, 3))
        }

        assertEquals(existing, result)
        assertTrue(!opened)
        assertArrayEquals(byteArrayOf(4, 5, 6), existing.readBytes())
    }
}
