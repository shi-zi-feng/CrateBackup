package io.cratebackup.app.data

import io.cratebackup.app.domain.ActiveBackupState
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.ArchiveRecord
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * 双轨并发备份执行轨道类型枚举。
 *
 * 用于标识单个应用在双轨调度器中所处的执行通道，便于进度汇总与上层界面展示。
 *
 * @property label 面向用户的中文轨道名称。
 */
enum class BackupTrack(val label: String) {
    /**
     * 主线突出显示一个正在打包的大应用，其他任务独立上报各自进度。
     */
    MAIN_LARGE("主线大应用轨道"),

    /**
     * 并发轨道显示小应用，以及启用动态调度时同时运行的其他大应用。
     */
    FAST_SMALL("快车道小应用轨道")
}

/**
 * 待备份应用列表按体积阈值分流后的双轨任务划分结果。
 *
 * 两个子列表均严格保留原始传入列表中的相对顺序。
 *
 * @property largeApps 分配到主线轨道顺序执行的大应用列表（体积 `>= 阈值`）。
 * @property smallApps 分配到快车道线程池并发执行的小应用列表（体积 `< 阈值`）。
 */
data class DualTrackSplit(
    val largeApps: List<AppItem>,
    val smallApps: List<AppItem>
)

/**
 * 双轨并发备份过程中的线程安全实时进度快照。
 *
 * 每次回调均提供不可变快照副本，调用方可安全在主线程或 `StateFlow` 中消费，无需额外加锁。
 *
 * @property totalApps 本批次待备份应用总数。
 * @property completedKeys 已成功完成打包的应用唯一键（`appKey`）集合快照。
 * @property failedKeys 打包失败的应用唯一键（`appKey`）到失败原因的映射快照。
 * @property activeKeys 当前正在运行的应用唯一键总集合（主线正在运行项 + 快车道并发运行项）。
 * @property activeMainTrackKey 当前主线轨道正在打包的大应用唯一键；空闲时为 `null`。
 * @property activeFastTrackKeys 除主线外同时打包的应用唯一键集合。
 * @property overallProgressFraction 整批次汇总进度比例（`0.0f..1.0f`），由已终态项与各活跃项实时进度共同计算。
 * @property latestApp 触发本次进度更新的应用项（若有）。
 * @property latestTrack 触发本次进度更新的所属轨道（若有）。
 * @property latestState 触发本次进度更新的单应用实时状态（若有）。
 * @property cancelled 当前批次是否已收到取消信号。
 * @property activeMainApp 当前主线轨道正在打包的大应用元数据；主线空闲时为 `null`。
 * @property activeMainState 当前主线轨道大应用的最新实时进度快照（与快车道进度严格隔离，防止切片进度互相覆盖）。
 * @property totalSpeedBytesPerSec 当前所有在途工作线程的汇总瞬时速率（字节/秒）。
 * @property inFlightBytesProcessed 当前所有在途应用累计已处理的字节数估算。
 * @property inFlightTotalBytes 当前所有在途应用累计待处理的总字节数估算。
 * @property fractions 当前活跃应用各自的单调进度，锁内复制后用于队列展示。
 */
data class DualTrackProgressSnapshot(
    val totalApps: Int,
    val completedKeys: Set<String>,
    val failedKeys: Map<String, String>,
    val activeKeys: Set<String>,
    val activeMainTrackKey: String?,
    val activeFastTrackKeys: Set<String>,
    val overallProgressFraction: Float,
    val latestApp: AppItem?,
    val latestTrack: BackupTrack?,
    val latestState: ActiveBackupState?,
    val cancelled: Boolean,
    val activeMainApp: AppItem? = null,
    val activeMainState: ActiveBackupState? = null,
    val totalSpeedBytesPerSec: Long = 0L,
    val inFlightBytesProcessed: Long = 0L,
    val inFlightTotalBytes: Long = 0L,
    val fractions: Map<String, Float> = emptyMap()
)

/**
 * 双轨并发备份批次执行完毕后的最终汇总结果。
 *
 * @property records 本批次成功生成的全部归档记录列表。
 * @property completedKeys 本批次成功完成的应用唯一键（`appKey`）集合。
 * @property failedKeys 本批次失败的应用唯一键（`appKey`）与错误原因映射。
 * @property cancelled 本批次是否因主动取消或协程取消而提前终止。
 * @property totalSourceBytesProcessed 本批次成功项累计处理的原始字节总量。
 * @property totalArchiveBytesWritten 本批次成功项累计落盘的归档文件字节总量。
 * @property largeAppsCount 本批次划入主线轨道的大应用数量。
 * @property smallAppsCount 本批次划入快车道的小应用数量。
 */
data class DualTrackBatchResult(
    val records: List<ArchiveRecord>,
    val completedKeys: Set<String>,
    val failedKeys: Map<String, String>,
    val cancelled: Boolean,
    val totalSourceBytesProcessed: Long,
    val totalArchiveBytesWritten: Long,
    val largeAppsCount: Int,
    val smallAppsCount: Int
)

/**
 * 大小应用双轨并发备份调度器。
 *
 * 生产入口传入 [policy] 在动态并发额度内领取任务，主线仅用于突出显示首个活跃大应用。
 * 省略策略的调用保留原双轨分流规则。各路共享取消信号，进度快照在状态锁内复制后顺序派发。
 *
 * @property policy 批次并发策略，传空时使用固定大小的双轨队列。
 * @property estimateBytes 按本次勾选范围估算工作量，未知数据量返回零以限制首次并发。
 *
 * @property smallAppThresholdBytes 大小应用分流阈值（字节），默认 `100 MiB`。
 * @property smallAppConcurrency 快车道并发线程数，默认 `3`。
 * @property mainTrackDispatcher 主线轨道执行的协程调度器，默认 [Dispatchers.IO]。
 * @property progressEmitIntervalMs 中间进度快照的最小合并节流间隔（毫秒），默认 `33ms`；任务起止与取消状态始终立即派发。
 */
class DualTrackBackupScheduler(
    private val smallAppThresholdBytes: Long = SMALL_APP_THRESHOLD_BYTES,
    private val smallAppConcurrency: Int = DEFAULT_SMALL_APP_CONCURRENCY,
    private val mainTrackDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val progressEmitIntervalMs: Long = DEFAULT_PROGRESS_EMIT_INTERVAL_MS,
    private val policy: BatchConcurrency? = null,
    private val estimateBytes: (AppItem) -> Long = { app ->
        if (app.dataSizeBytes < 0) 0L else resolveAppTotalSizeBytes(app)
    }
) {
    init {
        require(smallAppThresholdBytes > 0L) { "大小应用分流阈值必须大于 0 字节" }
        require(smallAppConcurrency >= 1) { "快车道并发数必须至少为 1" }
        require(progressEmitIntervalMs >= 0L) { "进度节流间隔不能为负数" }
    }

    /**
     * 调度应用打包并隔离进度回调。当提供策略时，任务在 IO 协程上按设备负载动态领取；
     * 固定双轨模式下主线顺序执行，附加线程池在批次结束或取消时关闭。
     * - 当 [cancelCheck] 返回 `true`、任一任务返回 `cancelled = true` 或外层协程取消时，两条轨道不再领取新任务。
     * - 单个应用在 [taskRunner] 中抛出的非取消异常会被捕获并记录为该应用失败，不会中断同轨或另一轨道的其余应用。
     *
     * @param apps 待备份的完整应用列表。
     * @param cancelCheck 共享取消信号检查函数（例如检查取消标志文件是否存在）。
     * @param onProgress 线程安全的实时进度快照回调（在锁外触发）。
     * @param onItemFinished 可选单应用终态回调（在单个应用成功、失败或取消后触发）。
     * @param taskRunner 单应用实际打包执行体，参数依次为应用项、1-based 全局序号、所属轨道与单应用进度回调。
     * @return 整批次执行完成后的 [DualTrackBatchResult] 汇总结果。
     */
    suspend fun execute(
        apps: List<AppItem>,
        cancelCheck: () -> Boolean = { false },
        onProgress: (DualTrackProgressSnapshot) -> Unit = {},
        onItemFinished: (suspend (AppItem, BackupTrack, SingleBackupOutcome) -> Unit)? = null,
        taskRunner: suspend (
            app: AppItem,
            index: Int,
            track: BackupTrack,
            onItemProgress: (ActiveBackupState) -> Unit
        ) -> SingleBackupOutcome
    ): DualTrackBatchResult {
        if (apps.isEmpty()) {
            return DualTrackBatchResult(
                records = emptyList(),
                completedKeys = emptySet(),
                failedKeys = emptyMap(),
                cancelled = cancelCheck(),
                totalSourceBytesProcessed = 0L,
                totalArchiveBytesWritten = 0L,
                largeAppsCount = 0,
                smallAppsCount = 0
            )
        }

        val split = partitionApps(apps, smallAppThresholdBytes)
        val totalApps = apps.size
        // 为每个应用固定 1-based 全局序号，避免并发场景下按索引查找产生 O(N) 扫描。
        val appIndexByKey = LinkedHashMap<String, Int>(totalApps).apply {
            apps.forEachIndexed { idx, app -> put(app.appKey, idx + 1) }
        }

        val sharedCancelled = AtomicBoolean(cancelCheck())
        val stateLock = Any()
        // 多路进度在状态锁外串行派发，防止旧快照晚到导致已完成的卡片重新亮起。
        val dispatchLock = Any()
        val completedKeys = LinkedHashSet<String>()
        val failedKeys = LinkedHashMap<String, String>()
        val records = ArrayList<ArchiveRecord>()
        var activeMainKey: String? = null
        var activeMainApp: AppItem? = null
        var activeMainState: ActiveBackupState? = null
        val activeFastKeys = LinkedHashSet<String>()
        val inProgressFractions = HashMap<String, Float>()
        val inProgressSpeeds = HashMap<String, Long>()
        val inProgressBytes = HashMap<String, Long>()
        val inProgressTotals = HashMap<String, Long>()
        var lastThrottledEmitNanos = 0L
        val emitIntervalNanos = progressEmitIntervalMs * 1_000_000L
        var totalSourceBytes = 0L
        var totalArchiveBytes = 0L

        /**
         * 判断当前批次是否已进入取消状态（综合外部取消标志与内部共享取消标记）。
         */
        fun isCancelledNow(): Boolean {
            if (sharedCancelled.get()) return true
            if (cancelCheck()) {
                sharedCancelled.set(true)
                return true
            }
            return false
        }

        /**
         * 在锁内构造不可变进度快照并在锁外回调 [onProgress]，防止回调内部加锁引发死锁。
         *
         * 当 [forceEmit] 为 `false` 且距上次派发不足 [emitIntervalNanos] 时跳过本次中间帧派发，
         * 避免多路并发工作线程触发高频状态风暴。
         *
         * @param latestApp 触发本次更新的应用项。
         * @param latestTrack 触发本次更新的所属轨道。
         * @param latestState 触发本次更新的单应用实时状态。
         * @param forceEmit 是否强制立即派发（任务起止、取消切换等关键节点设为 `true`）。
         */
        fun emitSnapshot(
            latestApp: AppItem?,
            latestTrack: BackupTrack?,
            latestState: ActiveBackupState?,
            forceEmit: Boolean = true
        ): Unit = synchronized(dispatchLock) dispatch@{
            val snapshot = synchronized(stateLock) {
                val nowNanos = System.nanoTime()
                if (!forceEmit && emitIntervalNanos > 0L && (nowNanos - lastThrottledEmitNanos) < emitIntervalNanos) {
                    return@dispatch
                }
                lastThrottledEmitNanos = nowNanos

                val activeUnion = LinkedHashSet<String>(activeFastKeys.size + 1)
                activeMainKey?.let { activeUnion.add(it) }
                activeUnion.addAll(activeFastKeys)

                val terminalCount = completedKeys.size + failedKeys.size
                var inFlightSum = 0f
                for (fraction in inProgressFractions.values) {
                    inFlightSum += fraction.coerceIn(0f, 1f)
                }
                var speedSum = 0L
                for (speed in inProgressSpeeds.values) {
                    speedSum += speed.coerceAtLeast(0L)
                }
                var bytesSum = 0L
                for (bytes in inProgressBytes.values) {
                    bytesSum += bytes.coerceAtLeast(0L)
                }
                var totalsSum = 0L
                for (total in inProgressTotals.values) {
                    totalsSum += total.coerceAtLeast(0L)
                }
                val overall = ((terminalCount.toFloat() + inFlightSum) / totalApps.toFloat())
                    .coerceIn(0f, 1f)

                DualTrackProgressSnapshot(
                    totalApps = totalApps,
                    completedKeys = completedKeys.toSet(),
                    failedKeys = LinkedHashMap(failedKeys),
                    activeKeys = activeUnion,
                    activeMainTrackKey = activeMainKey,
                    activeFastTrackKeys = activeFastKeys.toSet(),
                    overallProgressFraction = overall,
                    latestApp = latestApp,
                    latestTrack = latestTrack,
                    latestState = latestState,
                    cancelled = sharedCancelled.get(),
                    activeMainApp = activeMainApp,
                    activeMainState = activeMainState,
                    totalSpeedBytesPerSec = speedSum,
                    inFlightBytesProcessed = bytesSum,
                    inFlightTotalBytes = totalsSum,
                    fractions = inProgressFractions.toMap()
                )
            }
            onProgress(snapshot)
        }

        /**
         * 执行单个应用的完整生命周期：登记活跃态、运行打包体、隔离异常、落账终态并通知进度。
         */
        suspend fun runSingleTask(app: AppItem, preferred: BackupTrack) {
            // 在进入活跃态前再次复核取消信号，避免并发队列刚取出任务瞬间取消已生效仍启动新打包。
            if (isCancelledNow() || !currentCoroutineContext().isActive) {
                sharedCancelled.set(true)
                return
            }
            val key = app.appKey
            val itemIndex = appIndexByKey[key] ?: 1

            val track = synchronized(stateLock) {
                val chosen = if (preferred == BackupTrack.MAIN_LARGE && activeMainKey == null) {
                    BackupTrack.MAIN_LARGE
                } else BackupTrack.FAST_SMALL
                if (chosen == BackupTrack.MAIN_LARGE) {
                    activeMainKey = key
                    activeMainApp = app
                    activeMainState = null
                } else {
                    activeFastKeys.add(key)
                }
                inProgressFractions[key] = 0f
                inProgressSpeeds[key] = 0L
                inProgressBytes[key] = 0L
                inProgressTotals[key] = resolveAppTotalSizeBytes(app)
                chosen
            }
            emitSnapshot(latestApp = app, latestTrack = track, latestState = null, forceEmit = true)

            var outcome: SingleBackupOutcome? = null
            try {
                outcome = taskRunner(app, itemIndex, track) { state ->
                    // 每次进度上报都同步刷新共享取消标记，确保另一条轨道与 UI 立即感知取消态。
                    val cancelledNow = isCancelledNow()
                    val fraction = state.progressFraction.coerceIn(0f, 1f)
                    synchronized(stateLock) {
                        val previous = inProgressFractions[key] ?: 0f
                        inProgressFractions[key] = maxOf(previous, fraction)
                        inProgressSpeeds[key] = state.speedBytesPerSec.coerceAtLeast(0L)
                        inProgressBytes[key] = state.bytesProcessed.coerceAtLeast(0L)
                        if (state.totalBytes > 0L) {
                            inProgressTotals[key] = state.totalBytes
                        }
                        if (track == BackupTrack.MAIN_LARGE && activeMainKey == key) {
                            activeMainState = state
                        }
                    }
                    emitSnapshot(
                        latestApp = app,
                        latestTrack = track,
                        latestState = state,
                        forceEmit = cancelledNow
                    )
                }
            } catch (ce: CancellationException) {
                sharedCancelled.set(true)
                // 若是外部协程被结构化取消而非仅文件标记取消，则先清理活跃态再向上传播取消异常。
                if (!currentCoroutineContext().isActive) {
                    throw ce
                }
                outcome = SingleBackupOutcome(cancelled = true)
            } catch (t: Throwable) {
                outcome = SingleBackupOutcome(error = t.message?.takeIf { it.isNotBlank() } ?: "备份任务发生未知异常")
            } finally {
                val finalOutcome = outcome
                synchronized(stateLock) {
                    if (track == BackupTrack.MAIN_LARGE && activeMainKey == key) {
                        activeMainKey = null
                        activeMainApp = null
                        activeMainState = null
                    } else {
                        activeFastKeys.remove(key)
                    }
                    inProgressFractions.remove(key)
                    inProgressSpeeds.remove(key)
                    inProgressBytes.remove(key)
                    inProgressTotals.remove(key)

                    if (finalOutcome != null) {
                        when {
                            finalOutcome.cancelled -> {
                                sharedCancelled.set(true)
                            }
                            finalOutcome.record != null -> {
                                completedKeys.add(key)
                                failedKeys.remove(key)
                                records.add(finalOutcome.record)
                                totalSourceBytes += finalOutcome.sourceBytesProcessed.coerceAtLeast(0L)
                                totalArchiveBytes += finalOutcome.record.archiveSizeBytes.coerceAtLeast(0L)
                            }
                            else -> {
                                completedKeys.remove(key)
                                failedKeys[key] = finalOutcome.error?.ifBlank { "未知错误" } ?: "未知错误"
                            }
                        }
                    }
                }
                emitSnapshot(latestApp = app, latestTrack = track, latestState = null, forceEmit = true)
            }

            val resolvedOutcome = outcome
            if (onItemFinished != null) {
                try {
                    onItemFinished(app, track, resolvedOutcome)
                } catch (ce: CancellationException) {
                    sharedCancelled.set(true)
                    throw ce
                } catch (_: Throwable) {
                    // 回调异常不得影响其余正在运行的备份任务。
                }
            }
        }

        if (policy != null) {
            policy.execute(
                items = apps,
                key = { it.appKey },
                bytes = estimateBytes,
                cancelled = { isCancelledNow() }
            ) { app ->
                val large = estimateBytes(app).let { it <= 0L || it >= smallAppThresholdBytes }
                runSingleTask(app, if (large) BackupTrack.MAIN_LARGE else BackupTrack.FAST_SMALL)
            }
        } else {
            val fastWorkerCount = minOf(smallAppConcurrency, split.smallApps.size)
            val fastTrackExecutor: ExecutorService? = if (fastWorkerCount > 0) {
                createFastTrackExecutor(fastWorkerCount)
            } else {
                null
            }
            val fastTrackDispatcher = fastTrackExecutor?.asCoroutineDispatcher()

            try {
                coroutineScope {
                    val mainTrackJob = async(mainTrackDispatcher) {
                        for (app in split.largeApps) {
                            if (isCancelledNow() || !isActive) {
                                sharedCancelled.set(true)
                                break
                            }
                            runSingleTask(app, BackupTrack.MAIN_LARGE)
                        }
                    }

                    val fastTrackJob = async {
                        if (fastTrackDispatcher == null || split.smallApps.isEmpty()) return@async
                        // 使用无锁并发队列供固定数量 worker 拉取，确保严格不超过 smallAppConcurrency 路并发。
                        val smallQueue = ConcurrentLinkedQueue(split.smallApps)
                        val workers = List(fastWorkerCount) {
                            async(fastTrackDispatcher) {
                                while (true) {
                                    if (isCancelledNow() || !isActive) {
                                        sharedCancelled.set(true)
                                        break
                                    }
                                    val nextApp = smallQueue.poll() ?: break
                                    runSingleTask(nextApp, BackupTrack.FAST_SMALL)
                                }
                            }
                        }
                        workers.awaitAll()
                    }

                    mainTrackJob.await()
                    fastTrackJob.await()
                }
            } finally {
                // 无论正常完成、取消还是异常，均确保独立固定线程池被及时关闭回收。
                runCatching { fastTrackDispatcher?.close() }
                runCatching { fastTrackExecutor?.shutdownNow() }
            }
        }

        return synchronized(stateLock) {
            DualTrackBatchResult(
                records = records.toList(),
                completedKeys = completedKeys.toSet(),
                failedKeys = LinkedHashMap(failedKeys),
                cancelled = sharedCancelled.get(),
                totalSourceBytesProcessed = totalSourceBytes,
                totalArchiveBytesWritten = totalArchiveBytes,
                largeAppsCount = split.largeApps.size,
                smallAppsCount = split.smallApps.size
            )
        }
    }

    /**
     * 为快车道小应用轨道创建固定大小的命名守护线程池。
     *
     * @param concurrency 固定线程数量（默认 3）。
     * @return 新建的 [ExecutorService] 实例，调用方必须在 `finally` 中关闭。
     */
    private fun createFastTrackExecutor(concurrency: Int): ExecutorService {
        val threadId = AtomicInteger(1)
        val factory = ThreadFactory { runnable ->
            Thread(runnable, "cratebackup-fast-track-${threadId.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
        return Executors.newFixedThreadPool(concurrency, factory)
    }

    companion object {
        /**
         * 大小应用自动分流阈值常量：100 MB（`100 * 1024 * 1024` 字节）。
         *
         * 预估总大小严格小于此值的应用进入快车道 3 路并发池，大于等于此值的应用进入主线单路顺序执行。
         */
        const val SMALL_APP_THRESHOLD_BYTES: Long = 100L * 1024L * 1024L

        /**
         * 快车道小应用线程池默认并发路数。
         */
        const val DEFAULT_SMALL_APP_CONCURRENCY: Int = 3

        /**
         * 中间进度回调默认合并节流间隔（毫秒，约 30Hz，避免 4 路并发刷新风暴）。
         */
        const val DEFAULT_PROGRESS_EMIT_INTERVAL_MS: Long = 33L

        /**
         * 解析单个应用的预估总字节大小。
         *
         * 优先读取 [AppItem.estimatedSizeBytes]；若其尚未填充（`<= 0`），则回落为
         * `apkSizeBytes + dataSizeBytes.coerceAtLeast(0L)`。
         *
         * @param app 待评估的应用元数据。
         * @return 非负预估总字节数。
         */
        fun resolveAppTotalSizeBytes(app: AppItem): Long {
            if (app.estimatedSizeBytes > 0L) return app.estimatedSizeBytes
            val apk = app.apkSizeBytes.coerceAtLeast(0L)
            val data = app.dataSizeBytes.coerceAtLeast(0L)
            return apk + data
        }

        /**
         * 将待备份应用列表按体积阈值分流为主线大应用队列与快车道小应用队列。
         *
         * 分流规则：
         * - `resolveAppTotalSizeBytes(app) >= thresholdBytes` -> 主线轨道（[DualTrackSplit.largeApps]）。
         * - `resolveAppTotalSizeBytes(app) < thresholdBytes` -> 快车道轨道（[DualTrackSplit.smallApps]）。
         *
         * @param apps 原始待备份应用列表。
         * @param thresholdBytes 大小应用分流阈值（默认 [SMALL_APP_THRESHOLD_BYTES]）。
         * @return 保持原始相对顺序的双轨划分结果 [DualTrackSplit]。
         */
        fun partitionApps(
            apps: List<AppItem>,
            thresholdBytes: Long = SMALL_APP_THRESHOLD_BYTES
        ): DualTrackSplit {
            val large = ArrayList<AppItem>()
            val small = ArrayList<AppItem>()
            for (app in apps) {
                if (resolveAppTotalSizeBytes(app) >= thresholdBytes) {
                    large.add(app)
                } else {
                    small.add(app)
                }
            }
            return DualTrackSplit(largeApps = large, smallApps = small)
        }
    }
}
