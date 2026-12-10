package io.cratebackup.app.data

import io.cratebackup.app.domain.ActiveBackupState
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.BackupStage
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.nativebridge.BackupNativeEngine
import io.cratebackup.app.nativebridge.BackupProgressCallback
import io.cratebackup.app.nativebridge.NativeCreateBackupResult
import io.cratebackup.app.nativebridge.NativeRestoreBackupResult
import io.cratebackup.app.nativebridge.NativeVerifyArchiveResult
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [DualTrackBackupScheduler] 双轨并发调度器与 [BackupPipelineRepository] 并发线程安全单元测试。
 *
 * 覆盖 100 MB 大小应用分流、主线串行 + 快车道 3 路并行重叠执行、单应用异常隔离、
 * 共享取消信号联动以及多线程并发写入临时暂存目录与归档索引的竞态回归验证。
 */
class DualTrackBackupSchedulerTest {

    /**
     * JUnit 临时目录规则，用于隔离测试用模拟 APK、工作暂存目录、归档输出目录与索引文件。
     */
    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 验证 100 MB 阈值常量与分流逻辑：严格小于 100 MB 划入快车道，大于等于 100 MB 划入主线，
     * 并在 `estimatedSizeBytes == 0` 时回落使用 `apkSizeBytes + dataSizeBytes`，同时保持原相对顺序。
     */
    @Test
    fun partitionApps_splitsAt100MbThresholdAndPreservesOrder() {
        assertEquals(100L * 1024L * 1024L, DualTrackBackupScheduler.SMALL_APP_THRESHOLD_BYTES)

        val mb = 1024L * 1024L
        val smallA = buildApp("small.a", 12L * mb)
        val exactThreshold = buildApp("large.exact", 100L * mb)
        val smallB = buildApp("small.b", 99L * mb)
        val largeFallback = AppItem(
            packageName = "com.example.large.fallback",
            appName = "大体积回落",
            versionName = "1.0",
            versionCode = 1L,
            apkPaths = emptyList(),
            estimatedSizeBytes = 0L,
            isSystemApp = false,
            accentColors = emptyList(),
            apkSizeBytes = 60L * mb,
            dataSizeBytes = 50L * mb
        )

        val split = DualTrackBackupScheduler.partitionApps(
            listOf(smallA, exactThreshold, smallB, largeFallback)
        )

        assertEquals(listOf(exactThreshold.appKey, largeFallback.appKey), split.largeApps.map { it.appKey })
        assertEquals(listOf(smallA.appKey, smallB.appKey), split.smallApps.map { it.appKey })
    }

    /**
     * 验证双轨并发核心契约：
     * 1. 主线大应用轨道最大并发数严格等于 1（顺序独占执行）；
     * 2. 快车道小应用线程池并发度达到 3 且绝不超过 3；
     * 3. 主线与快车道在同一时间窗口内真正并行推进，实时进度快照能同时观测到双轨活跃键。
     */
    @Test
    fun execute_runsLargeAppsSequentiallyWhileFastTrackRunsThreeWayConcurrently() = runBlocking {
        val mb = 1024L * 1024L
        val largeApps = listOf(
            buildApp("large.1", 150L * mb),
            buildApp("large.2", 220L * mb)
        )
        val smallApps = (1..6).map { idx ->
            buildApp("small.$idx", (10L + idx) * mb)
        }

        val mainActive = AtomicInteger(0)
        val mainMaxConcurrency = AtomicInteger(0)
        val fastActive = AtomicInteger(0)
        val fastMaxConcurrency = AtomicInteger(0)
        val fastThreeReachedLatch = CountDownLatch(3)
        val mainStartedLatch = CountDownLatch(1)
        val observedDualTrackOverlap = AtomicBoolean(false)
        val fastThreadNames = CopyOnWriteArrayList<String>()

        val scheduler = DualTrackBackupScheduler(
            smallAppThresholdBytes = DualTrackBackupScheduler.SMALL_APP_THRESHOLD_BYTES,
            smallAppConcurrency = DualTrackBackupScheduler.DEFAULT_SMALL_APP_CONCURRENCY
        )

        val result = scheduler.execute(
            apps = largeApps + smallApps,
            onProgress = { snapshot ->
                if (snapshot.activeMainTrackKey != null && snapshot.activeFastTrackKeys.isNotEmpty()) {
                    observedDualTrackOverlap.set(true)
                }
            },
            taskRunner = { app, _, track, onItemProgress ->
                if (track == BackupTrack.MAIN_LARGE) {
                    val cur = mainActive.incrementAndGet()
                    updateMax(mainMaxConcurrency, cur)
                    mainStartedLatch.countDown()
                    try {
                        // 等待快车道进入 3 路并行以确认双轨真实重叠执行，避免因机器调度偶发错过观测窗口。
                        fastThreeReachedLatch.await(3, TimeUnit.SECONDS)
                        onItemProgress(
                            ActiveBackupState(
                                isRunning = true,
                                currentApp = app,
                                stage = BackupStage.SLICING,
                                progressFraction = 0.5f
                            )
                        )
                        Thread.sleep(40L)
                        SingleBackupOutcome(
                            record = buildRecord(app),
                            sourceBytesProcessed = app.estimatedSizeBytes
                        )
                    } finally {
                        mainActive.decrementAndGet()
                    }
                } else {
                    fastThreadNames.add(Thread.currentThread().name)
                    val cur = fastActive.incrementAndGet()
                    updateMax(fastMaxConcurrency, cur)
                    fastThreeReachedLatch.countDown()
                    try {
                        // 首批 3 个小应用短暂同步等待，确保在测试环境下稳定触发 3 路满载与主线重叠。
                        fastThreeReachedLatch.await(3, TimeUnit.SECONDS)
                        mainStartedLatch.await(3, TimeUnit.SECONDS)
                        onItemProgress(
                            ActiveBackupState(
                                isRunning = true,
                                currentApp = app,
                                stage = BackupStage.SLICING,
                                progressFraction = 0.5f
                            )
                        )
                        Thread.sleep(30L)
                        SingleBackupOutcome(
                            record = buildRecord(app),
                            sourceBytesProcessed = app.estimatedSizeBytes
                        )
                    } finally {
                        fastActive.decrementAndGet()
                    }
                }
            }
        )

        assertFalse(result.cancelled)
        assertEquals(2, result.largeAppsCount)
        assertEquals(6, result.smallAppsCount)
        assertEquals(8, result.records.size)
        assertEquals(8, result.completedKeys.size)
        assertTrue(result.failedKeys.isEmpty())
        assertEquals("主线大应用轨道必须严格串行", 1, mainMaxConcurrency.get())
        assertEquals("快车道小应用轨道必须达到并限制在 3 路并发", 3, fastMaxConcurrency.get())
        assertTrue("主线与快车道应在同一时间窗口并行推进", observedDualTrackOverlap.get())
        assertTrue(
            "快车道应运行在独立命名的固定线程池上",
            fastThreadNames.all { it.startsWith("cratebackup-fast-track-") }
        )
    }

    /**
     * 验证单应用失败隔离：无论大应用抛出未捕获异常，还是小应用返回错误结果，
     * 均仅记录对应失败项而不影响两条轨道中其余应用的正常完成。
     */
    @Test
    fun execute_isolatesSingleAppExceptionAndErrorWithoutStoppingOtherTasks() = runBlocking {
        val mb = 1024L * 1024L
        val apps = listOf(
            buildApp("large.throw", 180L * mb),
            buildApp("large.ok", 120L * mb),
            buildApp("small.err", 15L * mb),
            buildApp("small.ok1", 20L * mb),
            buildApp("small.ok2", 25L * mb)
        )

        val scheduler = DualTrackBackupScheduler()
        val result = scheduler.execute(
            apps = apps,
            taskRunner = { app, _, _, _ ->
                when (app.packageName) {
                    "com.example.large.throw" -> throw IllegalStateException("模拟磁盘读取异常")
                    "com.example.small.err" -> SingleBackupOutcome(error = "模拟权限不足")
                    else -> SingleBackupOutcome(
                        record = buildRecord(app),
                        sourceBytesProcessed = app.estimatedSizeBytes
                    )
                }
            }
        )

        assertFalse(result.cancelled)
        assertEquals(3, result.completedKeys.size)
        assertEquals(2, result.failedKeys.size)
        assertEquals("模拟磁盘读取异常", result.failedKeys["0:com.example.large.throw"])
        assertEquals("模拟权限不足", result.failedKeys["0:com.example.small.err"])
        assertTrue(result.completedKeys.contains("0:com.example.large.ok"))
        assertTrue(result.completedKeys.contains("0:com.example.small.ok1"))
        assertTrue(result.completedKeys.contains("0:com.example.small.ok2"))
    }

    /**
     * 验证两条轨道共享取消信号：当取消标记置位后，主线与快车道均立即停止领取后续未开始的任务，
     * 并在退出后清空活跃运行键集合。
     */
    @Test
    fun execute_sharedCancelSignalStopsRemainingAppsOnBothTracks() = runBlocking {
        val mb = 1024L * 1024L
        val apps = (1..4).map { buildApp("large.$it", 140L * mb) } +
            (1..9).map { buildApp("small.$it", 10L * mb) }

        val cancelled = AtomicBoolean(false)
        val startedCount = AtomicInteger(0)
        var lastSnapshot: DualTrackProgressSnapshot? = null

        val scheduler = DualTrackBackupScheduler()
        val result = scheduler.execute(
            apps = apps,
            cancelCheck = { cancelled.get() },
            onProgress = { snapshot -> lastSnapshot = snapshot },
            taskRunner = { app, _, _, _ ->
                val seq = startedCount.incrementAndGet()
                delay(20L)
                if (seq >= 2) {
                    cancelled.set(true)
                    SingleBackupOutcome(cancelled = true)
                } else {
                    SingleBackupOutcome(
                        record = buildRecord(app),
                        sourceBytesProcessed = app.estimatedSizeBytes
                    )
                }
            }
        )

        assertTrue(result.cancelled)
        assertTrue("取消后不应继续执行剩余全部任务", startedCount.get() < apps.size)
        assertTrue("调度结束后活跃运行集合应清空", lastSnapshot?.activeKeys.orEmpty().isEmpty())
    }

    /**
     * 验证在双轨多线程并发调度下反复调用 [BackupPipelineRepository.backupSingleApp]：
     * 临时暂存目录隔离且全部回收、并发生成的归档文件名无冲突、[ArchiveCatalogStore] 索引写入无丢记录。
     */
    @Test
    fun concurrentBackupSingleApp_throughDualTrackSchedulerIsThreadSafeWithoutFileOrCatalogCollision() = runBlocking {
        val mb = 1024L * 1024L
        val outputDir = tempFolder.newFolder("dual_out")
        val workCache = tempFolder.newFolder("dual_work")
        val catalogStore = ArchiveCatalogStore(File(tempFolder.root, "dual_catalog.json"))
        val cancelFlag = File(tempFolder.root, "dual_cancel.flag")

        val fakeApk = tempFolder.newFile("shared_base.apk").apply {
            writeText("cratebackup-concurrent-apk-payload", Charsets.UTF_8)
        }

        val apps = listOf(
            buildApp("large.alpha", 150L * mb, apkPath = fakeApk.absolutePath),
            buildApp("large.beta", 200L * mb, apkPath = fakeApk.absolutePath)
        ) + (1..8).map { idx ->
            buildApp("small.item$idx", (5L + idx) * mb, apkPath = fakeApk.absolutePath)
        }

        val repo = BackupPipelineRepository(
            workCacheDir = workCache,
            nativeEngine = ConcurrentSafeFakeEngine(),
            rootShellHelper = RootShellHelper(),
            catalogStore = catalogStore
        )
        val settings = BackupSettings(
            oobeCompleted = true,
            mode = BackupMode.NON_ROOT,
            backupDirPath = outputDir.absolutePath,
            compressionLevel = CompressionLevel.FAST
        )

        val scheduler = DualTrackBackupScheduler()
        val batchResult = scheduler.execute(
            apps = apps,
            cancelCheck = { cancelFlag.exists() },
            taskRunner = { app, index, _, onItemProgress ->
                repo.backupSingleApp(
                    app = app,
                    index = index,
                    totalApps = apps.size,
                    settings = settings,
                    effectivePassphrase = null,
                    cancelFlagFile = cancelFlag,
                    completedPackages = emptySet(),
                    failedPackages = emptyMap(),
                    sessionId = "dual_session_01",
                    sessionLabel = "双轨并发回归测试",
                    onStateUpdate = onItemProgress
                )
            }
        )

        assertFalse(batchResult.cancelled)
        assertTrue("并发备份不应出现任何失败项: ${batchResult.failedKeys}", batchResult.failedKeys.isEmpty())
        assertEquals(apps.size, batchResult.records.size)
        assertEquals(
            "所有归档输出文件路径必须互不冲突",
            apps.size,
            batchResult.records.map { it.archivePath }.distinct().size
        )
        assertEquals(
            "所有归档记录 ID 必须严格唯一",
            apps.size,
            batchResult.records.map { it.id }.distinct().size
        )

        val persisted = catalogStore.loadRecords(pruneMissing = true)
        assertEquals("索引文件应完整落盘全部并发归档记录", apps.size, persisted.size)
        assertTrue(
            "全部临时暂存目录应在 finally 中清理完毕",
            workCache.listFiles().orEmpty().isEmpty()
        )
    }

    /**
     * 原子更新并发峰值记录器（无锁 CAS 循环）。
     *
     * @param maxTarget 保存历史峰值的原子整型。
     * @param candidate 当前瞬时并发数。
     */
    private fun updateMax(maxTarget: AtomicInteger, candidate: Int) {
        while (true) {
            val prev = maxTarget.get()
            if (candidate <= prev) return
            if (maxTarget.compareAndSet(prev, candidate)) return
        }
    }

    /**
     * 构造测试用 [AppItem]。
     *
     * @param shortName 包名后缀。
     * @param estimatedSizeBytes 预估总大小（字节）。
     * @param apkPath 可选 APK 文件路径。
     * @return 构造完成的 [AppItem]。
     */
    private fun buildApp(
        shortName: String,
        estimatedSizeBytes: Long,
        apkPath: String = "/fake/$shortName.apk"
    ): AppItem = AppItem(
        packageName = "com.example.$shortName",
        appName = "应用-$shortName",
        versionName = "1.0.0",
        versionCode = 1L,
        apkPaths = listOf(apkPath),
        estimatedSizeBytes = estimatedSizeBytes,
        isSystemApp = false,
        accentColors = emptyList(),
        apkSizeBytes = estimatedSizeBytes,
        dataSizeBytes = 0L
    )

    /**
     * 根据测试应用构造最小合法 [ArchiveRecord]。
     *
     * @param app 对应应用元数据。
     * @return 模拟归档记录。
     */
    private fun buildRecord(app: AppItem): ArchiveRecord = ArchiveRecord(
        id = "rec_${app.packageName}",
        packageName = app.packageName,
        appName = app.appName,
        versionName = app.versionName,
        backupMode = BackupMode.NON_ROOT,
        archivePath = "/tmp/${app.packageName}.cbak",
        archiveSizeBytes = 1024L,
        blake3Hash = "hash_${app.packageName}",
        encrypted = false,
        createdAtEpochMs = System.currentTimeMillis(),
        compressionLevel = CompressionLevel.FAST
    )

    /**
     * 线程安全的纯 JVM 替身原生备份引擎，用于验证多线程并发调用 [BackupPipelineRepository.backupSingleApp]。
     */
    private class ConcurrentSafeFakeEngine : BackupNativeEngine {
        private val seq = AtomicInteger(0)

        /**
         * 返回替身引擎版本号。
         *
         * @return 固定测试版本标识。
         */
        override fun engineVersion(): String = "cratebackup-core concurrent-fake"

        /**
         * 模拟并发打包：短暂休眠制造并发交错，向目标路径以 UTF-8 写入独立内容并回传分片进度。
         *
         * @return 成功的模拟打包结果。
         */
        override fun createBackup(
            manifestJson: String,
            sourcePaths: List<String>,
            archiveEntries: List<String>,
            outputPath: String,
            compressionLevel: Int,
            passphrase: String?,
            cancelFlagPath: String,
            callback: BackupProgressCallback
        ): NativeCreateBackupResult {
            val id = seq.incrementAndGet()
            callback.onProgress(16, 64, 256L, 1024L, 1024L * 1024L)
            Thread.sleep(15L)
            val outFile = File(outputPath)
            outFile.parentFile?.mkdirs()
            outFile.writeText("archive-payload-$id:$manifestJson", Charsets.UTF_8)
            callback.onProgress(64, 64, 1024L, 1024L, 2048L * 1024L)
            return NativeCreateBackupResult(
                ok = true,
                archivePath = outFile.absolutePath,
                archiveSize = outFile.length(),
                blake3 = "blake3_concurrent_$id",
                encrypted = !passphrase.isNullOrEmpty()
            )
        }

        /**
         * 替身校验实现（本测试不调用）。
         *
         * @return 固定有效结果。
         */
        override fun verifyArchive(
            archivePath: String,
            expectedBlake3: String?,
            passphrase: String?
        ): NativeVerifyArchiveResult = NativeVerifyArchiveResult(ok = true, valid = true)

        /**
         * 替身还原实现（本测试不调用）。
         *
         * @return 固定成功结果。
         */
        override fun restoreBackup(
            archivePath: String,
            targetDir: String,
            passphrase: String?,
            cancelFlagPath: String,
            callback: BackupProgressCallback
        ): NativeRestoreBackupResult = NativeRestoreBackupResult(ok = true)
    }
}
