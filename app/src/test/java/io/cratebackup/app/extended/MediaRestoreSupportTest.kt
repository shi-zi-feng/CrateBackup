package io.cratebackup.app.extended

import java.io.ByteArrayInputStream
import java.util.concurrent.CancellationException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证相册重复检测按完整字节比较，并在大文件流读取期间响应取消。
 */
class MediaRestoreSupportTest {

    /**
     * 验证相同内容生成相同摘要，任一字节不同都会生成不同内容键。
     *
     * 回归风险：若重复索引丢失 SHA-256 内容校验，可能误跳过同大小的不同照片或视频。
     */
    @Test
    fun sha256_distinguishesChangedMediaBytes() {
        val content = ByteArray(ExtendedFileOperations.COPY_BUFFER_BYTES + 3) { (it % 251).toByte() }
        val changed = content.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
        val originalKey = MediaRestoreSupport.digestKey(
            MediaRestoreSupport.sha256(ByteArrayInputStream(content), { false })
        )
        val sameKey = MediaRestoreSupport.digestKey(
            MediaRestoreSupport.sha256(ByteArrayInputStream(content.copyOf()), { false })
        )
        val changedKey = MediaRestoreSupport.digestKey(
            MediaRestoreSupport.sha256(ByteArrayInputStream(changed), { false })
        )

        assertTrue(originalKey == sameKey)
        assertFalse(originalKey == changedKey)
    }

    /**
     * 验证重复比较遍历大媒体文件时会传播取消，避免恢复取消后继续读取完整视频。
     *
     * 回归风险：数 GB 视频在去重比较期间无视取消，导致界面长期显示仍在恢复。
     */
    @Test
    fun sha256_propagatesCancellationBetweenChunks() {
        val content = ByteArray(ExtendedFileOperations.COPY_BUFFER_BYTES * 2) { 7 }
        var checks = 0

        try {
            MediaRestoreSupport.sha256(ByteArrayInputStream(content)) {
                checks++
                checks > 1
            }
            throw AssertionError("预期取消异常未传播")
        } catch (_: CancellationException) {
            assertTrue(checks > 1)
        }
    }
}
