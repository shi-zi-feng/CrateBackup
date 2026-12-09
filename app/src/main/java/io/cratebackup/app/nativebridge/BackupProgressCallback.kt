package io.cratebackup.app.nativebridge

/**
 * Rust 原生备份/还原进度回调接口。
 *
 * 由 JNI 层在工作线程中周期性触发，用于将底层字节处理进度与 64 分片（4×4×4 亚克力体素块）进度
 * 实时传递回 Kotlin 管道层并驱动界面动画。实现方不得在回调中执行阻塞 I/O 或抛出未捕获异常。
 */
interface BackupProgressCallback {

    /**
     * 当底层打包或解包进度推进时触发。
     *
     * @param chunkIndex 当前已完成的逻辑分片序号，范围通常为 `0..totalChunks`。
     * @param totalChunks 总逻辑分片数（默认 64，对应 4×4×4 亚克力体素立方体）。
     * @param bytesProcessed 当前已处理的原始字节数。
     * @param totalBytes 本次任务预估的总字节数。
     * @param speedBytesPerSec 当前估算的吞吐速率（字节/秒）。
     */
    fun onProgress(
        chunkIndex: Int,
        totalChunks: Int,
        bytesProcessed: Long,
        totalBytes: Long,
        speedBytesPerSec: Long
    )
}
