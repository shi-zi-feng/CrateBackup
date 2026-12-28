package io.cratebackup.app.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 前台和定时任务共享的进程内归档访问门。允许并发备份和校验，恢复、删除和回收独占。
 * 先取得访问权再进入索引和 CDC 锁，持有期间不得再次申请访问权。
 */
internal object ArchiveOperationGate {
    /** 独占操作排队后阻止新任务进入，避免持续备份使清理长期饥饿。 */
    private val admission = Mutex()

    /** 每个并发任务登记一个完成信号，仅在同步块内增删或复制，等待和磁盘操作均在块外。 */
    private val readers = mutableSetOf<CompletableDeferred<Unit>>()

    /**
     * 保护从选取增量基线到提交新记录的完整时间段，也用于只读校验。
     * @param block 在 IO 调度器运行的操作，异常和取消原样传播。
     * @return 操作结果，退出时同步释放占用，无需等待可取消的锁。
     */
    suspend fun <T> shared(block: suspend CoroutineScope.() -> T): T {
        val done = CompletableDeferred<Unit>()
        admission.withLock { synchronized(readers) { readers.add(done) } }
        try {
            return withContext(Dispatchers.IO, block)
        } finally {
            synchronized(readers) { readers.remove(done) }
            done.complete(Unit)
        }
    }

    /**
     * 等待所有在途操作退出，阻止使用中的归档、索引和分块被删。
     * @param block 在 IO 调度器内重新读取索引并执行独占操作，异常和取消自动释放入口。
     * @return 操作结果。
     */
    suspend fun <T> exclusive(block: suspend CoroutineScope.() -> T): T = admission.withLock {
        synchronized(readers) { readers.toList() }.forEach { it.await() }
        withContext(Dispatchers.IO, block)
    }
}
