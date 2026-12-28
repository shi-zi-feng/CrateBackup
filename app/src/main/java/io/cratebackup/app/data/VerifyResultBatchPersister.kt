package io.cratebackup.app.data

import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.VerifyState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 批量校验索引合并写回的单次刷盘结果快照。
 *
 * @property flushedCount 本次成功持久化到索引的归档状态条数。
 * @property records 最近一次成功写入后返回的完整归档记录列表；尚未成功写入时为 `null`。
 * @property error 写入失败时捕获的异常对象；全部成功或无待写数据时为 `null`。
 * @property unpersistedCount 刷盘结束后仍滞留在待写缓冲区中的未落盘条数。
 */
internal data class VerifyPersistFlushResult(
    val flushedCount: Int,
    val records: List<ArchiveRecord>?,
    val error: Throwable?,
    val unpersistedCount: Int
)

/**
 * 批量并发校验结果的索引合并持久化协调器。
 *
 * 将并发校验工作协程逐条产出的 [VerifyState] 缓存在内存中，按有界批次（[maxBatchSize]）
 * 与定时窗口（[flushIntervalMs]）合并为单次持锁批量写入，大幅降低大仓库场景下反复整文件重写 JSON 的开销。
 *
 * 并发与取消安全契约：
 * - 缓冲读写受内部轻量锁 [stateLock] 保护，绝不在持有同步锁期间挂起；
 * - 落盘操作受 [flushMutex] 串行保护，避免重叠写回；
 * - 遇到 [CancellationException] 时将未提交快照回退至待写队列并原样重新抛出，绝不吞掉取消信号；
 * - 遇到普通 I/O 异常时保留待写快照以备后续重试，同时记录错误供上层如实提示用户；
 * - 结束、取消或异常收尾时通过 [finishAndFlushAll] 在 [NonCancellable] 上下文中安全提交全部已完成结果。
 *
 * @property persistBatch 执行单次持锁批量合并写入的持久化动作（通常绑定 [ArchiveCatalogStore.updateVerifyStates]）。
 * @property maxBatchSize 触发立即合并写回的缓冲区条目上限，默认 16 条。
 * @property flushIntervalMs 定时合并写回的时间窗口（毫秒），默认 400 毫秒。
 * @property clockMs 单调毫秒时钟来源，默认基于 `System.nanoTime()`。
 */
internal class VerifyResultBatchPersister(
    private val persistBatch: suspend (Map<String, VerifyState>) -> List<ArchiveRecord>,
    private val maxBatchSize: Int = DEFAULT_MAX_BATCH_SIZE,
    private val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {

    init {
        require(maxBatchSize > 0) { "maxBatchSize 必须大于 0" }
        require(flushIntervalMs > 0L) { "flushIntervalMs 必须大于 0" }
    }

    /** 保护待提交缓冲区与状态字段的同步锁，严禁在持锁期间调用挂起函数。 */
    private val stateLock = Any()

    /** 串行化持久化刷盘调用，避免有界批次刷盘与定时刷盘重入。 */
    private val flushMutex = Mutex()

    /** 尚未落盘的归档 ID 到校验状态的合并映射（同 ID 后写入覆盖旧值）。 */
    private val pending = LinkedHashMap<String, VerifyState>()

    /** 最近一次成功落盘返回的归档列表快照。 */
    private var latestRecords: List<ArchiveRecord>? = null

    /** 最近一次刷盘失败的异常，后续整批刷盘成功后自动清除。 */
    private var lastPersistError: Throwable? = null

    /** 最近一次刷盘的时间戳（毫秒）。 */
    private var lastFlushTimeMs: Long = clockMs()

    /** 定时合并刷盘协程引用，收尾时统一取消并等待退出。 */
    private var periodicFlushJob: Job? = null

    /**
     * 在给定协程作用域内启动定时合并刷盘循环。
     *
     * 即使单批待写条数未达到 [maxBatchSize]，每隔 [flushIntervalMs] 也会将已完成的结果落盘一次，
     * 兼顾批量合并效率与中途进程被回收时的数据持久性。
     *
     * @param scope 承载定时刷盘循环的协程作用域（通常为校验批次协程自身）。
     */
    fun startPeriodicFlush(scope: CoroutineScope) {
        synchronized(stateLock) {
            if (periodicFlushJob?.isActive == true) return
            periodicFlushJob = scope.launch {
                while (isActive) {
                    delay(flushIntervalMs)
                    if (hasPending()) {
                        flushPending()
                    }
                }
            }
        }
    }

    /**
     * 登记单条已完成的校验结果；达到有界批次上限或超过合并时间窗口时立即触发一次批量落盘。
     *
     * @param archiveId 已完成校验的归档记录 ID。
     * @param verifyState 该归档的校验终态（如 `VALID`、`CORRUPTED` 或 `UNKNOWN`）。
     * @return 若本次触发了刷盘则返回刷盘结果，否则返回 `null`。
     */
    suspend fun record(
        archiveId: String,
        verifyState: VerifyState
    ): VerifyPersistFlushResult? {
        val shouldFlushNow = synchronized(stateLock) {
            pending[archiveId] = verifyState
            pending.size >= maxBatchSize || (clockMs() - lastFlushTimeMs) >= flushIntervalMs
        }
        return if (shouldFlushNow) flushPending() else null
    }

    /**
     * 将当前缓冲区中已累积的校验结果一次性合并写入归档索引。
     *
     * 若写入过程中发生取消，会将本次尚未确认落盘的条目回填至缓冲区（不覆盖期间新产生的结果）并重新抛出
     * [CancellationException]；若发生普通异常则回填条目并记录错误，交由后续刷盘重试或收尾上报。
     *
     * @return 本次刷盘结果快照。
     */
    suspend fun flushPending(): VerifyPersistFlushResult = flushMutex.withLock {
        val snapshot = synchronized(stateLock) {
            if (pending.isEmpty()) {
                return@withLock VerifyPersistFlushResult(
                    flushedCount = 0,
                    records = latestRecords,
                    error = lastPersistError,
                    unpersistedCount = 0
                )
            }
            LinkedHashMap(pending).also { pending.clear() }
        }
        try {
            val updatedRecords = persistBatch(snapshot)
            synchronized(stateLock) {
                latestRecords = updatedRecords
                lastFlushTimeMs = clockMs()
                if (pending.isEmpty()) {
                    lastPersistError = null
                }
                VerifyPersistFlushResult(
                    flushedCount = snapshot.size,
                    records = updatedRecords,
                    error = lastPersistError,
                    unpersistedCount = pending.size
                )
            }
        } catch (cancelled: CancellationException) {
            // 取消期间尚未确认写入完成，回填未提交条目以便外层在 NonCancellable 收尾中安全补写。
            requeueUncommittedSnapshot(snapshot)
            throw cancelled
        } catch (error: Throwable) {
            requeueUncommittedSnapshot(snapshot)
            synchronized(stateLock) {
                lastPersistError = error
                VerifyPersistFlushResult(
                    flushedCount = 0,
                    records = latestRecords,
                    error = error,
                    unpersistedCount = pending.size
                )
            }
        }
    }

    /**
     * 结束定时合并循环并在 [NonCancellable] 上下文中安全提交全部已完成结果与收尾清理状态。
     *
     * [cleanupStates] 仅用于清理未完成项的历史残留状态（如将磁盘遗留的 `VERIFYING` 复位为 `UNKNOWN`），
     * 使用 `putIfAbsent` 合并，确保已完成项的真实校验结果始终优先。
     *
     * @param cleanupStates 可选的未完成归档状态清理映射。
     * @return 最终刷盘结果快照；若写入失败则 [VerifyPersistFlushResult.error] 非空。
     */
    suspend fun finishAndFlushAll(
        cleanupStates: Map<String, VerifyState> = emptyMap()
    ): VerifyPersistFlushResult = withContext(NonCancellable) {
        val tickerJob = synchronized(stateLock) {
            periodicFlushJob.also { periodicFlushJob = null }
        }
        tickerJob?.cancel()
        runCatching { tickerJob?.join() }

        if (cleanupStates.isNotEmpty()) {
            synchronized(stateLock) {
                for ((archiveId, fallbackState) in cleanupStates) {
                    pending.putIfAbsent(archiveId, fallbackState)
                }
            }
        }
        flushPending()
    }

    /**
     * 判断当前缓冲区是否存在尚未落盘的校验结果。
     *
     * @return 存在待写条目时返回 `true`。
     */
    fun hasPending(): Boolean = synchronized(stateLock) { pending.isNotEmpty() }

    /**
     * 获取当前尚未通过后续刷盘消除的最近一次持久化异常。
     *
     * @return 异常对象；若当前无未恢复写入失败则返回 `null`。
     */
    fun currentError(): Throwable? = synchronized(stateLock) { lastPersistError }

    /**
     * 将未能确认落盘的快照条目回填到 [pending] 队列中，且不覆盖期间针对同一归档产生的更新结果。
     *
     * @param snapshot 未能完成提交的状态映射快照。
     */
    private fun requeueUncommittedSnapshot(snapshot: Map<String, VerifyState>) {
        synchronized(stateLock) {
            for ((archiveId, state) in snapshot) {
                pending.putIfAbsent(archiveId, state)
            }
        }
    }

    companion object {
        /** 默认有界批次大小：最多累积 16 条校验结果后立即触发一次合并写回。 */
        const val DEFAULT_MAX_BATCH_SIZE: Int = 16

        /** 默认定时合并周期（毫秒）：最长延迟 400ms 将已完成结果合并落盘。 */
        const val DEFAULT_FLUSH_INTERVAL_MS: Long = 400L
    }
}
