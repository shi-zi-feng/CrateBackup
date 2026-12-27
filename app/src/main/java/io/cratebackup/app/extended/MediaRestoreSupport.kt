package io.cratebackup.app.extended

import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CancellationException

/**
 * 表示相册文件恢复中实际新增与内容重复而跳过的数量。
 *
 * @property restoredCount 已发布到目标媒体库的新文件数。
 * @property skippedDuplicateCount 与目标文件夹已有媒体内容完全一致、因此跳过的文件数。
 */
internal data class MediaRestoreReport(
    val restoredCount: Int,
    val skippedDuplicateCount: Int
)

/**
 * 提供照片和视频恢复共用的字节级重复判断。
 *
 * 文件流由调用方打开并关闭。本对象不缓存媒体内容，逐块计算摘要时按调用方的取消回调及时中止。
 */
internal object MediaRestoreSupport {

    /**
     * 对媒体流计算 SHA-256 摘要，供恢复批次按文件夹与长度缓存已有内容指纹。
     *
     * @param input 待读取的媒体流，由调用方关闭。
     * @param shouldCancel 取消状态检测回调，每次读取前调用。
     * @return 固定长度的 SHA-256 摘要字节。
     * @throws java.io.IOException 当流读取失败时传播。
     * @throws CancellationException 当恢复任务取消时传播。
     */
    fun sha256(input: InputStream, shouldCancel: () -> Boolean): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(ExtendedFileOperations.COPY_BUFFER_BYTES)
        while (true) {
            if (shouldCancel()) throw CancellationException("相册重复检测已取消")
            val read = input.read(buffer)
            if (read < 0) return digest.digest()
            if (read > 0) digest.update(buffer, 0, read)
        }
    }

    /**
     * 将摘要转换为无换行的 Base64 键，便于集合进行内容相等比较。
     *
     * @param digest 摘要字节。
     * @return 可用于内存集合查重的确定性文本键。
     */
    fun digestKey(digest: ByteArray): String = Base64.getEncoder().encodeToString(digest)

}
