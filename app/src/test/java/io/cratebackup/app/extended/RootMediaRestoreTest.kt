package io.cratebackup.app.extended

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证 Root 相册恢复等待媒体扫描回调的协程契约。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RootMediaRestoreTest {

    /**
     * 验证必须收到本批次全部扫描回调后才结束等待，防止恢复完成提示早于媒体库索引完成。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun awaitScanBatch_waitsUntilEveryCallbackCompletes() = runTest {
        var scanCallback: ((Boolean) -> Unit)? = null
        val waiting = async {
            RootMediaRestore.awaitScanBatch(listOf("one.jpg", "two.jpg")) { _, callback ->
                scanCallback = callback
            }
        }

        runCurrent()
        assertFalse(waiting.isCompleted)
        scanCallback?.invoke(true)
        runCurrent()
        assertFalse(waiting.isCompleted)
        scanCallback?.invoke(true)
        runCurrent()

        assertTrue(waiting.await())
    }

    /**
     * 验证任一空媒体结果或扫描提交异常都作为索引失败返回，避免误报全部文件均已入库。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun awaitScanBatch_reportsCallbackAndSubmissionFailures() = runTest {
        val callbackFailure = RootMediaRestore.awaitScanBatch(listOf("one.jpg", "two.jpg")) { _, callback ->
            callback(true)
            callback(false)
        }
        val submissionFailure = RootMediaRestore.awaitScanBatch(listOf("one.jpg")) { _, _ ->
            throw IllegalStateException("扫描服务不可用")
        }

        assertFalse(callbackFailure)
        assertFalse(submissionFailure)
    }

    /**
     * 验证空批次不会调用扫描器，且取消等待会向上传播，防止空任务误触系统服务或吞掉超时取消。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun awaitScanBatch_skipsEmptyInputAndPropagatesCancellation() = runTest {
        var scannerStarted = false
        assertTrue(RootMediaRestore.awaitScanBatch(emptyList()) { _, _ -> scannerStarted = true })
        assertFalse(scannerStarted)

        val waiting = async {
            RootMediaRestore.awaitScanBatch(listOf("one.jpg")) { _, _ -> }
        }
        runCurrent()
        waiting.cancelAndJoin()

        assertTrue(waiting.isCancelled)
    }

    /**
     * 验证回传的媒体相对路径校验拒绝越界段、反斜杠、空字符与空路径段，防止拼接路径时越界。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun isValidRelativeMediaPath_rejectsTraversalBackslashAndNul() {
        assertTrue(RootMediaRestore.isValidRelativeMediaPath("DCIM/Camera/IMG_001.jpg"))
        assertTrue(RootMediaRestore.isValidRelativeMediaPath("clip.mp4"))
        assertFalse(RootMediaRestore.isValidRelativeMediaPath(""))
        assertFalse(RootMediaRestore.isValidRelativeMediaPath("/DCIM/a.jpg"))
        assertFalse(RootMediaRestore.isValidRelativeMediaPath("DCIM/a.jpg/"))
        assertFalse(RootMediaRestore.isValidRelativeMediaPath("DCIM//a.jpg"))
        assertFalse(RootMediaRestore.isValidRelativeMediaPath("DCIM/../a.jpg"))
        assertFalse(RootMediaRestore.isValidRelativeMediaPath("DCIM/./a.jpg"))
        assertFalse(RootMediaRestore.isValidRelativeMediaPath("DCIM\\Camera/a.jpg"))
        assertFalse(RootMediaRestore.isValidRelativeMediaPath("DCIM/a\u0000.jpg"))
    }
}
