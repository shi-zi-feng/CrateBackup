package io.cratebackup.app.data

import io.cratebackup.app.domain.ActiveBackupState
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.BackupStage
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.nativebridge.BackupNativeEngine
import io.cratebackup.app.nativebridge.BackupProgressCallback
import io.cratebackup.app.nativebridge.NativeCreateBackupResult
import io.cratebackup.app.nativebridge.NativeRestoreBackupResult
import io.cratebackup.app.nativebridge.NativeVerifyArchiveResult
import io.cratebackup.app.viewmodel.CrateBackupViewModel
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 备份中途取消全链路回归单元测试。
 *
 * 重点覆盖：
 * 1. 打包 APK 中途触发取消时，[BackupPipelineRepository.backupSingleApp] 快速返回 `cancelled = true`，
 *    且彻底清理临时暂存目录、残余 `.tmp` 文件与未提交归档，不向仓库索引写入半成品记录；
 * 2. 打包刚落盘但尚未提交仓库索引瞬间触发取消时，主动回滚并删除未提交 `.cbak` 文件；
 * 3. [DualTrackBackupScheduler] 在双轨并发场景下收到取消信号后立即阻断后续任务并汇总 `cancelled = true`；
 * 4. [CrateBackupViewModel.buildBatchTerminalState] 在取消场景下确定性输出 `BackupStage.CANCELLED` 与 `isRunning = false`。
 */
class BackupCancelFlowTest {

    /**
     * JUnit 临时目录规则，用于隔离测试 APK、暂存目录、输出目录、取消标志与索引文件。
     */
    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 验证 APK 打包中途写入取消标志后，`backupSingleApp` 立即返回 `cancelled = true`，
     * 并清理所有临时暂存目录、残余 `.tmp` 文件与未完成归档文件，且不写入仓库索引。
     *
     * 回归风险：防止取消后遗留半成品 `.tmp`/`.cbak` 文件或暂存目录泄漏。
     */
    @Test
    fun backupSingleApp_midStreamCancelCleansStagingTempAndUncommittedOutput() = runBlocking {
        val workDir = tempFolder.newFolder("work")
        val outputDir = tempFolder.newFolder("output")
        val catalogFile = File(tempFolder.root, "catalog.json")
        val cancelFlag = File(tempFolder.root, "cancel_mid.flag")
        val apkFile = File(tempFolder.root, "sample_base.apk").apply {
            writeText("mock-apk-bytes", Charsets.UTF_8)
        }

        val engine = CancelAwareFakeEngine(
            triggerCancelOnCall = true,
            leaveDirtyTempFile = true,
            returnCancelledResult = true
        )
        val catalogStore = ArchiveCatalogStore(catalogFile)
        val repository = BackupPipelineRepository(
            workCacheDir = workDir,
            nativeEngine = engine,
            rootShellHelper = RootShellHelper(),
            catalogStore = catalogStore
        )

        val outcome = repository.backupSingleApp(
            app = buildApp("com.example.midcancel", apkFile),
            index = 1,
            totalApps = 1,
            settings = buildSettings(outputDir),
            effectivePassphrase = null,
            cancelFlagFile = cancelFlag,
            completedPackages = emptySet(),
            failedPackages = emptyMap(),
            onStateUpdate = {}
        )

        assertTrue("中途取消必须返回 cancelled = true", outcome.cancelled)
        assertNull("取消后不得返回已提交归档记录", outcome.record)
        assertTrue("取消后仓库索引必须为空", catalogStore.loadRecords(pruneMissing = false).isEmpty())
        assertTrue(
            "取消后输出目录不得残留 .cbak 或 .tmp 文件",
            outputDir.listFiles().orEmpty().isEmpty()
        )
        assertTrue(
            "取消后工作缓存目录不得残留 staging 子目录",
            workDir.listFiles().orEmpty().isEmpty()
        )
    }

    /**
     * 验证原生引擎刚返回成功、尚未写入仓库索引前收到取消信号时，
     * `backupSingleApp` 放弃提交归档并删除刚落盘但未提交的 `.cbak` 文件。
     *
     * 回归风险：防止取消竞态导致已取消任务仍向仓库提交幽灵归档或残留未跟踪文件。
     */
    @Test
    fun backupSingleApp_cancelRightBeforeCommitRollsBackOutputFile() = runBlocking {
        val workDir = tempFolder.newFolder("work_race")
        val outputDir = tempFolder.newFolder("output_race")
        val catalogFile = File(tempFolder.root, "catalog_race.json")
        val cancelFlag = File(tempFolder.root, "cancel_race.flag")
        val apkFile = File(tempFolder.root, "race_base.apk").apply {
            writeText("mock-apk-race-bytes", Charsets.UTF_8)
        }

        val engine = CancelAwareFakeEngine(
            triggerCancelOnCall = true,
            leaveDirtyTempFile = false,
            returnCancelledResult = false
        )
        val catalogStore = ArchiveCatalogStore(catalogFile)
        val repository = BackupPipelineRepository(
            workCacheDir = workDir,
            nativeEngine = engine,
            rootShellHelper = RootShellHelper(),
            catalogStore = catalogStore
        )

        val outcome = repository.backupSingleApp(
            app = buildApp("com.example.racecancel", apkFile),
            index = 1,
            totalApps = 1,
            settings = buildSettings(outputDir),
            effectivePassphrase = null,
            cancelFlagFile = cancelFlag,
            completedPackages = emptySet(),
            failedPackages = emptyMap(),
            onStateUpdate = {}
        )

        assertTrue("提交前收到取消信号必须返回 cancelled = true", outcome.cancelled)
        assertNull("提交前取消不得产出归档记录", outcome.record)
        assertTrue("仓库索引不得包含被回滚的记录", catalogStore.loadRecords(pruneMissing = false).isEmpty())
        assertTrue(
            "输出目录不得残留未提交的 .cbak 文件",
            outputDir.listFiles().orEmpty().isEmpty()
        )
    }

    /**
     * 验证双轨并发调度器在进度上报期间检测到取消信号时，能够立即同步标记 `snapshot.cancelled = true`，
     * 阻止未启动的队列项继续执行，并在返回结果中准确报告 `cancelled = true`。
     *
     * 回归风险：防止取消后调度器继续领取后续小应用或无法退出等待。
     */
    @Test
    fun dualTrackScheduler_cancelDuringProgressStopsRemainingTasksDeterministically() = runBlocking {
        val mb = 1024L * 1024L
        val apps = listOf(
            buildApp("com.example.large1", null, 150L * mb),
            buildApp("com.example.large2", null, 180L * mb),
            buildApp("com.example.small1", null, 10L * mb),
            buildApp("com.example.small2", null, 12L * mb),
            buildApp("com.example.small3", null, 14L * mb),
            buildApp("com.example.small4", null, 16L * mb)
        )
        val cancelRequested = AtomicBoolean(false)
        val startedCount = AtomicInteger(0)
        val snapshots = CopyOnWriteArrayList<DualTrackProgressSnapshot>()
        val scheduler = DualTrackBackupScheduler(smallAppConcurrency = 2)

        val result = scheduler.execute(
            apps = apps,
            cancelCheck = { cancelRequested.get() },
            onProgress = { snapshots.add(it) },
            taskRunner = { app, index, _, onItemProgress ->
                startedCount.incrementAndGet()
                // 首个进入打包的任务立刻触发取消信号，模拟用户在打包 APK 过程中点击取消
                cancelRequested.set(true)
                onItemProgress(
                    ActiveBackupState(
                        isRunning = true,
                        currentApp = app,
                        currentIndex = index,
                        totalApps = apps.size,
                        stage = BackupStage.SLICING,
                        chunkIndex = 4,
                        progressFraction = 4f / 64f,
                        statusMessage = "正在高速打包 ${app.appName}"
                    )
                )
                SingleBackupOutcome(cancelled = true)
            }
        )

        assertTrue("调度器必须返回 cancelled = true", result.cancelled)
        assertTrue("至少存在一条快照即时反映 cancelled = true", snapshots.any { it.cancelled })
        assertTrue("取消后不应执行完整个 6 应用队列", startedCount.get() < apps.size)
    }

    /**
     * 验证批次终态构建器在 `cancelled = true` 时，无论已完成 0 个还是部分应用，
     * 均确定性输出 `isRunning = false` 与 `stage = BackupStage.CANCELLED`。
     *
     * 回归风险：防止取消终态被错误判定为 `FAILED` 或保持 `isRunning = true` 导致界面卡死。
     */
    @Test
    fun buildBatchTerminalState_whenCancelledAlwaysProducesCancelledNonRunningState() {
        val zeroDone = CrateBackupViewModel.buildBatchTerminalState(
            totalApps = 3,
            completedPackages = emptySet(),
            failedPackages = emptyMap(),
            cancelled = true,
            batchProcessedBytes = 0L,
            batchTotalBytes = 1024L,
            batchCompressedBytes = 0L,
            avgSpeedBytesPerSec = 0L,
            fallbackState = ActiveBackupState(
                isRunning = true,
                statusMessage = "正在安全取消并清理临时文件..."
            )
        )
        assertFalse("取消终态必须退出运行态", zeroDone.isRunning)
        assertEquals(BackupStage.CANCELLED, zeroDone.stage)
        assertTrue(zeroDone.statusMessage.contains("已取消"))

        val partialDone = CrateBackupViewModel.buildBatchTerminalState(
            totalApps = 3,
            completedPackages = setOf("0:com.example.a"),
            failedPackages = emptyMap(),
            cancelled = true,
            batchProcessedBytes = 512L,
            batchTotalBytes = 1024L,
            batchCompressedBytes = 256L,
            avgSpeedBytesPerSec = 512L,
            fallbackState = ActiveBackupState(isRunning = true)
        )
        assertFalse("部分完成后取消也必须退出运行态", partialDone.isRunning)
        assertEquals(BackupStage.CANCELLED, partialDone.stage)
        assertEquals(setOf("0:com.example.a"), partialDone.completedPackages)
    }

    /**
     * 构造最小测试应用元数据。
     *
     * @param packageName 应用包名。
     * @param apkFile 可选模拟 APK 文件。
     * @param estimatedBytes 预估体积（字节）。
     * @return 测试用 [AppItem]。
     */
    private fun buildApp(
        packageName: String,
        apkFile: File?,
        estimatedBytes: Long = 20L * 1024L * 1024L
    ): AppItem = AppItem(
        packageName = packageName,
        appName = packageName.substringAfterLast('.'),
        versionName = "1.0.0",
        versionCode = 1L,
        apkPaths = apkFile?.let { listOf(it.absolutePath) }.orEmpty(),
        estimatedSizeBytes = estimatedBytes,
        isSystemApp = false,
        accentColors = emptyList(),
        apkSizeBytes = apkFile?.length() ?: estimatedBytes
    )

    /**
     * 构造指向临时输出目录的无 Root 备份设置。
     *
     * @param outputDir 归档输出目录。
     * @return 测试用 [BackupSettings]。
     */
    private fun buildSettings(outputDir: File): BackupSettings = BackupSettings(
        mode = BackupMode.NON_ROOT,
        compressionLevel = CompressionLevel.FAST,
        encryptionEnabled = false,
        backupDirPath = outputDir.absolutePath,
        incrementalEnabled = false,
        cdcDedupeEnabled = false
    )

    /**
     * 可模拟中途取消及残余临时文件场景的纯 JVM 替身引擎。
     *
     * @property triggerCancelOnCall 是否在 `createBackup` 执行中途写入取消标志文件。
     * @property leaveDirtyTempFile 取消时是否故意遗留 `<outputPath>.tmp` 以验证仓库兜底清理。
     * @property returnCancelledResult 引擎返回值是否显式报告 `cancelled = true`。
     */
    private class CancelAwareFakeEngine(
        private val triggerCancelOnCall: Boolean,
        private val leaveDirtyTempFile: Boolean,
        private val returnCancelledResult: Boolean
    ) : BackupNativeEngine {

        /**
         * 返回替身引擎版本号。
         *
         * @return 固定测试版本号。
         */
        override fun engineVersion(): String = "cratebackup-core cancel-fake"

        /**
         * 模拟打包执行并在中途触发取消标志，可选择遗留 `.tmp` 或模拟落盘瞬间取消竞态。
         *
         * @return 模拟取消或成功结果。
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
            callback.onProgress(8, 64, 512L, 4096L, 1024L * 1024L)
            val tmpFile = File("$outputPath.tmp")
            tmpFile.parentFile?.mkdirs()
            tmpFile.writeText("partial-tmp-data", Charsets.UTF_8)

            if (triggerCancelOnCall && cancelFlagPath.isNotBlank()) {
                val flag = File(cancelFlagPath)
                flag.parentFile?.mkdirs()
                flag.writeText("cancel", Charsets.UTF_8)
            }

            if (returnCancelledResult) {
                if (!leaveDirtyTempFile) {
                    tmpFile.delete()
                }
                return NativeCreateBackupResult(
                    ok = false,
                    cancelled = true,
                    error = "cancelled"
                )
            }

            tmpFile.delete()
            val outFile = File(outputPath)
            outFile.writeText("uncommitted-archive", Charsets.UTF_8)
            return NativeCreateBackupResult(
                ok = true,
                archivePath = outFile.absolutePath,
                archiveSize = outFile.length(),
                blake3 = "fake_blake3_hash",
                encrypted = false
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
