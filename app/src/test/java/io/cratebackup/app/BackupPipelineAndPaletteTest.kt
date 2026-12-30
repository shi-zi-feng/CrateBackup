package io.cratebackup.app

import io.cratebackup.app.data.AppIconPaletteExtractor
import io.cratebackup.app.data.ArchiveCatalogStore
import io.cratebackup.app.data.BackupPipelineRepository
import io.cratebackup.app.data.BatchedRootStageResult
import io.cratebackup.app.data.ExternalStageResult
import io.cratebackup.app.data.RestoreOutcome
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.data.ShellCommandResult
import io.cratebackup.app.data.StagePacingConfig
import io.cratebackup.app.domain.AppBackupScope
import io.cratebackup.app.domain.AppCategory
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.AppSortField
import io.cratebackup.app.domain.ArchiveManifest
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.BackupStage
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.domain.QrPairingPayload
import io.cratebackup.app.domain.SortDirection
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.transfer.QrCodeHelper
import io.cratebackup.app.nativebridge.BackupNativeEngine
import io.cratebackup.app.nativebridge.BackupProgressCallback
import io.cratebackup.app.nativebridge.IncrementalBackupResult
import io.cratebackup.app.nativebridge.NativeCreateBackupResult
import io.cratebackup.app.nativebridge.NativeRestoreBackupResult
import io.cratebackup.app.nativebridge.NativeVerifyArchiveResult
import io.cratebackup.app.viewmodel.CrateBackupUiState
import io.cratebackup.app.viewmodel.CrateBackupViewModel
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [BackupPipelineRepository] 流水线（含 Root 多用户/系统应用/登录态保留）、分类过滤与 [AppIconPaletteExtractor] 单元测试。
 *
 * 使用纯 JVM 替身引擎与替身 Root 助手验证备份、校验、Root 系统应用还原容错、非 Root 还原及分类筛选，
 * 确保核心业务在无真机环境下可完整回归。
 */
class BackupPipelineAndPaletteTest {

    /**
     * JUnit 临时目录规则，隔离模拟 APK、工作缓存与输出归档目录。
     */
    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 验证备份单应用时阶段推进、归档索引落盘及批次元数据写入归档清单，
     * 校验前保持未确认，显式校验通过后才写入有效状态，避免把摘要当作已校验结果。
     */
    @Test
    fun backupSingleApp_emitsOrderedStagesAndWritesCatalog() = runTest {
        val fakeApk = tempFolder.newFile("demo_base.apk").apply {
            writeText("fake-apk-payload", Charsets.UTF_8)
        }
        val outputDir = tempFolder.newFolder("out")
        val workCache = tempFolder.newFolder("work")
        val catalogStore = ArchiveCatalogStore(File(tempFolder.root, "catalog.json"))
        val cancelFlag = File(tempFolder.root, "cancel.flag")

        val fakeEngine = FakeBackupNativeEngine()
        val repo = BackupPipelineRepository(
            workCacheDir = workCache,
            nativeEngine = fakeEngine,
            rootShellHelper = RootShellHelper(),
            catalogStore = catalogStore,
            pacing = StagePacingConfig(0L, 0L, 0L, 0L, 0L)
        )

        val app = AppItem(
            packageName = "io.demo.app",
            appName = "演示应用",
            versionName = "1.2.3",
            versionCode = 123L,
            apkPaths = listOf(fakeApk.absolutePath),
            estimatedSizeBytes = fakeApk.length(),
            isSystemApp = false,
            accentColors = AppIconPaletteExtractor.DEFAULT_ACRYLIC_PALETTE
        )
        val settings = BackupSettings(
            oobeCompleted = true,
            mode = BackupMode.NON_ROOT,
            backupDirPath = outputDir.absolutePath,
            compressionLevel = CompressionLevel.BALANCED,
            encryptionEnabled = false
        )

        val observedStages = ArrayList<BackupStage>()
        val outcome = repo.backupSingleApp(
            app = app,
            index = 1,
            totalApps = 1,
            settings = settings,
            effectivePassphrase = null,
            cancelFlagFile = cancelFlag,
            completedPackages = emptySet(),
            failedPackages = emptyMap(),
            sessionId = "batch_portable_test",
            sessionLabel = "跨设备批次测试",
            onStateUpdate = { state ->
                if (observedStages.lastOrNull() != state.stage) {
                    observedStages.add(state.stage)
                }
            }
        )

        assertFalse(outcome.cancelled)
        assertNotNull(outcome.record)
        assertEquals(
            listOf(
                BackupStage.SCANNING,
                BackupStage.SLICING
            ),
            observedStages
        )

        val saved = catalogStore.loadRecords(pruneMissing = true)
        assertEquals(1, saved.size)
        assertEquals("blake3_fake_hash_001", saved.first().blake3Hash)
        assertEquals(VerifyState.UNKNOWN, saved.first().verifiedState)
        assertEquals(VerifyState.VALID, repo.verifyArchive(saved.single(), passphrase = null).verifyState)
        assertEquals(VerifyState.VALID, catalogStore.loadRecords(pruneMissing = false).single().verifiedState)
        assertEquals("batch_portable_test", saved.first().sessionId)
        val manifest = ArchiveManifest.fromJsonString(fakeEngine.lastManifestJson.orEmpty())
        assertEquals("batch_portable_test", manifest?.sessionId)
        assertEquals("跨设备批次测试", manifest?.sessionLabel)
    }

    /**
     * 验证 Root 模式下分身/系统应用的完整备份与还原：
     * 备份前调用 `forceStopPackage`，打包 `data_ce`/`data_de`/`meta`，
     * 还原预装系统应用时即使 `pm install` 失败也跳过 APK 重装错误并完成 CE/DE 数据恢复与权限重授。
     */
    @Test
    fun rootBackupAndSystemAppRestore_preservesLoginMetaAndSkipsSystemApkReinstallFailure() = runTest {
        val fakeApk = tempFolder.newFile("sys_clone.apk").apply { writeBytes(ByteArray(128)) }
        val outputDir = tempFolder.newFolder("out_root")
        val workCache = tempFolder.newFolder("work_root")
        val catalogStore = ArchiveCatalogStore(File(tempFolder.root, "catalog_root.json"))
        val cancelFlag = File(tempFolder.root, "cancel_root.flag")

        val fakeRoot = FakeRootShellHelper(failApkInstall = true)
        val fakeEngine = FakeBackupNativeEngine()
        val repo = BackupPipelineRepository(
            workCacheDir = workCache,
            nativeEngine = fakeEngine,
            rootShellHelper = fakeRoot,
            catalogStore = catalogStore,
            pacing = StagePacingConfig(0L, 0L, 0L, 0L, 0L)
        )

        val systemCloneApp = AppItem(
            packageName = "com.miui.notes",
            appName = "笔记",
            versionName = "5.0",
            versionCode = 50L,
            apkPaths = listOf(fakeApk.absolutePath),
            estimatedSizeBytes = 128L,
            isSystemApp = true,
            accentColors = AppIconPaletteExtractor.DEFAULT_ACRYLIC_PALETTE,
            userId = 999,
            userLabel = "分身 #999",
            isClonedApp = true,
            hasPrivateData = true
        )

        var packingHookTriggered = false
        val backupOutcome = repo.backupSingleApp(
            app = systemCloneApp,
            index = 1,
            totalApps = 1,
            settings = BackupSettings(
                oobeCompleted = true,
                mode = BackupMode.ROOT,
                backupDirPath = outputDir.absolutePath
            ),
            effectivePassphrase = null,
            cancelFlagFile = cancelFlag,
            completedPackages = emptySet(),
            failedPackages = emptyMap(),
            onPackingComplete = { packingHookTriggered = true },
            onStateUpdate = {}
        )

        val record = backupOutcome.record
        assertNotNull(record)
        assertTrue(packingHookTriggered)
        assertTrue(backupOutcome.sourceBytesProcessed > 0L)
        assertTrue(fakeRoot.batchedStagedUsers.contains(999 to "com.miui.notes"))
        assertTrue(fakeEngine.lastArchiveEntries.contains("data_ce"))
        assertTrue(fakeEngine.lastArchiveEntries.contains("data_de"))
        assertTrue(fakeEngine.lastArchiveEntries.contains("meta"))
        assertEquals(999, record!!.userId)
        assertEquals("分身 #999", record.userLabel)
        assertTrue(record.isSystemApp)
        assertTrue(record.includesPrivateData)
        assertTrue(record.preservesLoginMeta)

        // 还原该系统应用归档：即使 pm install 返回失败，仍应继续恢复 CE/DE 数据并重授权限
        val restoreOutcome = repo.restoreArchive(
            archive = record,
            activeMode = BackupMode.ROOT,
            passphrase = null,
            onProgress = { _, _ -> }
        )
        assertTrue(restoreOutcome.message, restoreOutcome.success)
        assertEquals(1, fakeRoot.apkInstallCalls)
        assertTrue(fakeRoot.restoredCeDeUsers.contains(999 to "com.miui.notes"))
        assertEquals(listOf("android.permission.POST_NOTIFICATIONS"), fakeRoot.regrantedPermissions)
    }

    /**
     * 验证取消标志文件预先存在时，流水线立即中止并返回 `cancelled = true`。
     */
    @Test
    fun backupSingleApp_whenCancelFlagExists_returnsCancelledImmediately() = runTest {
        val fakeApk = tempFolder.newFile("cancel_demo.apk").apply { writeBytes(ByteArray(32)) }
        val outputDir = tempFolder.newFolder("out_cancel")
        val workCache = tempFolder.newFolder("work_cancel")
        val catalogStore = ArchiveCatalogStore(File(tempFolder.root, "catalog_cancel.json"))
        val cancelFlag = tempFolder.newFile("already_cancelled.flag")

        val repo = BackupPipelineRepository(
            workCacheDir = workCache,
            nativeEngine = FakeBackupNativeEngine(),
            rootShellHelper = RootShellHelper(),
            catalogStore = catalogStore,
            pacing = StagePacingConfig(0L, 0L, 0L, 0L, 0L)
        )
        val app = AppItem(
            packageName = "io.cancel.app",
            appName = "取消测试",
            versionName = "1.0",
            versionCode = 1L,
            apkPaths = listOf(fakeApk.absolutePath),
            estimatedSizeBytes = 32L,
            isSystemApp = false,
            accentColors = AppIconPaletteExtractor.DEFAULT_ACRYLIC_PALETTE
        )

        val outcome = repo.backupSingleApp(
            app = app,
            index = 1,
            totalApps = 1,
            settings = BackupSettings(backupDirPath = outputDir.absolutePath),
            effectivePassphrase = null,
            cancelFlagFile = cancelFlag,
            completedPackages = emptySet(),
            failedPackages = emptyMap(),
            onStateUpdate = {}
        )

        assertTrue(outcome.cancelled)
        assertTrue(catalogStore.loadRecords(pruneMissing = false).isEmpty())
    }

    /**
     * 验证非 Root 还原等待系统安装结果：确认安装才报告成功，取消或失败不会计作完整恢复。
     */
    @Test
    fun verifyAndNonRootRestore_launchesInstallerWithUnpackedApk() = runTest {
        val fakeApk = tempFolder.newFile("restore_src.apk").apply { writeBytes(ByteArray(64)) }
        val outputDir = tempFolder.newFolder("out_restore")
        val workCache = tempFolder.newFolder("work_restore")
        val catalogStore = ArchiveCatalogStore(File(tempFolder.root, "catalog_restore.json"))
        val cancelFlag = File(tempFolder.root, "cancel_restore.flag")

        var launchedApk: File? = null
        val fakeEngine = FakeBackupNativeEngine()
        val repo = BackupPipelineRepository(
            workCacheDir = workCache,
            nativeEngine = fakeEngine,
            rootShellHelper = RootShellHelper(),
            catalogStore = catalogStore,
            apkInstallerLauncher = { apk ->
                launchedApk = apk
                true
            },
            pacing = StagePacingConfig(0L, 0L, 0L, 0L, 0L)
        )

        val app = AppItem(
            packageName = "io.restore.app",
            appName = "还原测试",
            versionName = "3.0",
            versionCode = 30L,
            apkPaths = listOf(fakeApk.absolutePath),
            estimatedSizeBytes = 64L,
            isSystemApp = false,
            accentColors = AppIconPaletteExtractor.DEFAULT_ACRYLIC_PALETTE
        )
        val backupOutcome = repo.backupSingleApp(
            app = app,
            index = 1,
            totalApps = 1,
            settings = BackupSettings(backupDirPath = outputDir.absolutePath),
            effectivePassphrase = null,
            cancelFlagFile = cancelFlag,
            completedPackages = emptySet(),
            failedPackages = emptyMap(),
            onStateUpdate = {}
        )
        val record = backupOutcome.record!!

        val verifyOutcome = repo.verifyArchive(record, passphrase = null)
        assertEquals(VerifyState.VALID, verifyOutcome.verifyState)

        val restoreOutcome = repo.restoreArchive(
            archive = record,
            activeMode = BackupMode.NON_ROOT,
            passphrase = null,
            onProgress = { _, _ -> }
        )
        assertTrue(restoreOutcome.success)
        assertNotNull(launchedApk)
        assertEquals("base.apk", launchedApk?.name)

        val cancelledRepo = BackupPipelineRepository(
            workCacheDir = workCache,
            nativeEngine = fakeEngine,
            rootShellHelper = RootShellHelper(),
            catalogStore = catalogStore,
            apkInstallerLauncher = { false },
            pacing = StagePacingConfig(0L, 0L, 0L, 0L, 0L)
        )
        val cancelledRestore = cancelledRepo.restoreArchive(
            archive = record,
            activeMode = BackupMode.NON_ROOT,
            passphrase = null,
            onProgress = { _, _ -> }
        )
        assertFalse(cancelledRestore.success)
        assertTrue(cancelledRestore.message, cancelledRestore.message.contains("安装未完成"))
    }

    /**
     * 验证 [CrateBackupViewModel.filterApps] 分类筛选（全部/用户/分身/系统）与 `appKey` 独立区分能力。
     */
    @Test
    fun categoryFilterAndAppKey_separatesMainClonedAndSystemApps() {
        val mainWeChat = AppItem(
            packageName = "com.tencent.mm",
            appName = "微信",
            versionName = "8.0",
            versionCode = 80L,
            apkPaths = listOf("/base.apk"),
            estimatedSizeBytes = 100L,
            isSystemApp = false,
            accentColors = AppIconPaletteExtractor.DEFAULT_ACRYLIC_PALETTE,
            userId = 0,
            userLabel = "主空间",
            isClonedApp = false
        )
        val clonedWeChat = mainWeChat.copy(
            userId = 999,
            userLabel = "分身 #999",
            isClonedApp = true
        )
        val sysSettings = mainWeChat.copy(
            packageName = "com.android.settings",
            appName = "设置",
            isSystemApp = true
        )
        val all = listOf(mainWeChat, clonedWeChat, sysSettings)

        assertEquals("0:com.tencent.mm", mainWeChat.appKey)
        assertEquals("999:com.tencent.mm", clonedWeChat.appKey)
        assertEquals(3, CrateBackupViewModel.filterApps(all, AppCategory.ALL, "").size)
        assertEquals(listOf(mainWeChat), CrateBackupViewModel.filterApps(all, AppCategory.USER, ""))
        assertEquals(listOf(clonedWeChat), CrateBackupViewModel.filterApps(all, AppCategory.CLONED, ""))
        assertEquals(listOf(sysSettings), CrateBackupViewModel.filterApps(all, AppCategory.SYSTEM, ""))
        assertEquals(listOf(clonedWeChat), CrateBackupViewModel.filterApps(all, AppCategory.ALL, "999"))
    }

    /**
     * 验证批量结束终态 [CrateBackupViewModel.buildBatchTerminalState] 保留累计字节总量、64/64 分片与压缩对比摘要，
     * 并验证解耦后默认 [StagePacingConfig] 为零人工睡眠阻塞。
     */
    @Test
    fun completedBatchTerminalState_preservesBytesAndDefaultPacingIsZeroSleep() {
        val terminal = CrateBackupViewModel.buildBatchTerminalState(
            totalApps = 2,
            completedPackages = setOf("0:app.a", "0:app.b"),
            failedPackages = emptyMap(),
            cancelled = false,
            batchProcessedBytes = 29_300_000L,
            batchTotalBytes = 29_300_000L,
            batchCompressedBytes = 18_800_000L,
            avgSpeedBytesPerSec = 5_800_000L
        )

        assertEquals(BackupStage.COMPLETED, terminal.stage)
        assertFalse(terminal.isRunning)
        assertEquals(64, terminal.chunkIndex)
        assertEquals(1f, terminal.progressFraction)
        assertEquals(1f, terminal.batchProgressFraction)
        assertEquals(29_300_000L, terminal.bytesProcessed)
        assertEquals(29_300_000L, terminal.totalBytes)
        assertEquals(5_800_000L, terminal.speedBytesPerSec)
        assertTrue(terminal.statusMessage.contains("全部 2 个应用已封箱归档"))
        assertTrue(terminal.statusMessage.contains("→"))

        val cancelled = CrateBackupViewModel.buildBatchTerminalState(
            totalApps = 2,
            completedPackages = setOf("0:app.a"),
            failedPackages = emptyMap(),
            cancelled = true,
            batchProcessedBytes = 10L,
            batchTotalBytes = 20L,
            batchCompressedBytes = 8L,
            avgSpeedBytesPerSec = 2L,
            fallbackState = io.cratebackup.app.domain.ActiveBackupState(batchProgressFraction = 0.42f)
        )
        assertEquals(BackupStage.CANCELLED, cancelled.stage)
        assertEquals(0.42f, cancelled.batchProgressFraction)

        val defaultPacing = StagePacingConfig()
        assertEquals(0L, defaultPacing.scanningHoldMs)
        assertEquals(0L, defaultPacing.packingBoxHoldMs)
        assertEquals(0L, defaultPacing.sealingHoldMs)
        assertEquals(0L, defaultPacing.dispatchingHoldMs)
    }

    /**
     * 验证 [CrateBackupViewModel.groupArchivesIntoSessions] 按 `sessionId` 聚合批次并兼容旧归档按天分桶，
     * 且验证 [AppIconPaletteExtractor.normalizePixelGrid] 输出 16 格全不透明 ARGB 像素色阵。
     */
    @Test
    fun backupSessionGroupingAndIconPixelGridNormalization_workCorrectly() {
        val batchA1 = io.cratebackup.app.domain.ArchiveRecord(
            id = "u0_a_1",
            packageName = "pkg.a",
            appName = "应用A",
            versionName = "1.0",
            backupMode = BackupMode.ROOT,
            archivePath = "/tmp/a.cbak",
            archiveSizeBytes = 1000L,
            blake3Hash = "h1",
            encrypted = true,
            createdAtEpochMs = 1_765_300_000_000L,
            compressionLevel = CompressionLevel.BALANCED,
            sessionId = "batch_latest",
            sessionLabel = "2026-12-09 17:15 备份"
        )
        val batchA2 = batchA1.copy(
            id = "u0_b_2",
            packageName = "pkg.b",
            appName = "应用B",
            archiveSizeBytes = 2000L,
            encrypted = false,
            createdAtEpochMs = 1_765_300_010_000L
        )
        val legacy = batchA1.copy(
            id = "u0_c_3",
            packageName = "pkg.c",
            appName = "旧版应用",
            backupMode = BackupMode.NON_ROOT,
            archiveSizeBytes = 500L,
            encrypted = false,
            createdAtEpochMs = 1_700_000_000_000L,
            sessionId = "",
            sessionLabel = ""
        )

        val sessions = CrateBackupViewModel.groupArchivesIntoSessions(listOf(legacy, batchA1, batchA2))
        assertEquals(2, sessions.size)
        assertEquals("batch_latest", sessions[0].sessionId)
        assertEquals("2026-12-09 17:15 备份", sessions[0].label)
        assertEquals(2, sessions[0].archives.size)
        assertEquals(3000L, sessions[0].totalSizeBytes)
        assertEquals(1, sessions[0].encryptedCount)
        assertEquals(BackupMode.ROOT, sessions[0].backupMode)
        assertTrue(sessions[1].sessionId.startsWith("legacy_"))
        assertEquals(1, sessions[1].archives.size)

        // 验证 4×4 图标像素网格归一化：透明角提升为不透明 0xFF 暖牛皮纸兜底，实色保持不变
        val rawPixels = IntArray(16) { idx ->
            if (idx == 0) 0x00000000 else 0xFF33AAFF.toInt()
        }
        val normalized = AppIconPaletteExtractor.normalizePixelGrid(rawPixels, gridSize = 4)
        assertEquals(16, normalized.size)
        assertTrue(normalized.all { ((it ushr 24) and 0xFF) == 0xFF })
        assertEquals(0xFF33AAFF.toInt(), normalized[1])
    }

    /**
     * 验证 [AppBackupScope] 细粒度备份内容控制：
     * 1. 仅数据模式（`includeApk = false, includeData = true`）不打包 `apks/`，设置 `includesApk = false`，
     *    且 Root 还原时跳过 `pm install` 直接恢复私有数据与权限；
     * 2. 当旧清单低报但解包结果实际包含 APK 时，Root 还原以归档实物为准安装 APK；
     * 3. 仅本体模式（`includeApk = true, includeData = false`）仅打包 `apks/`，不触发 Root 数据暂存。
     */
    @Test
    fun appBackupScope_dataOnlyAndApkOnly_behaveCleanly() = runTest {
        val fakeApk = tempFolder.newFile("scope_demo.apk").apply { writeBytes(ByteArray(256)) }
        val outputDir = tempFolder.newFolder("out_scope")
        val workCache = tempFolder.newFolder("work_scope")
        val catalogStore = ArchiveCatalogStore(File(tempFolder.root, "catalog_scope.json"))
        val cancelFlag = File(tempFolder.root, "cancel_scope.flag")

        val fakeRoot = FakeRootShellHelper(failApkInstall = false)
        val fakeEngine = FakeBackupNativeEngine(restoreEntries = listOf("data_ce/state", "data_de/state"))
        val repo = BackupPipelineRepository(
            workCacheDir = workCache,
            nativeEngine = fakeEngine,
            rootShellHelper = fakeRoot,
            catalogStore = catalogStore
        )

        val app = AppItem(
            packageName = "com.demo.scope",
            appName = "范围测试",
            versionName = "2.0",
            versionCode = 20L,
            apkPaths = listOf(fakeApk.absolutePath),
            estimatedSizeBytes = 1024L,
            isSystemApp = false,
            accentColors = AppIconPaletteExtractor.DEFAULT_ACRYLIC_PALETTE,
            apkSizeBytes = 256L,
            dataSizeBytes = 768L
        )
        val rootSettings = BackupSettings(
            oobeCompleted = true,
            mode = BackupMode.ROOT,
            backupDirPath = outputDir.absolutePath
        )

        // 1. 仅数据备份
        val dataOnlyOutcome = repo.backupSingleApp(
            app = app,
            index = 1,
            totalApps = 1,
            settings = rootSettings,
            effectivePassphrase = null,
            cancelFlagFile = cancelFlag,
            completedPackages = emptySet(),
            failedPackages = emptyMap(),
            scope = AppBackupScope(includeApk = false, includeData = true),
            onStateUpdate = {}
        )
        val dataRecord = dataOnlyOutcome.record
        assertNotNull(dataRecord)
        assertFalse(dataRecord!!.includesApk)
        assertTrue(dataRecord.includesPrivateData)
        assertFalse(fakeEngine.lastArchiveEntries.any { it.startsWith("apks/") })
        assertTrue(fakeEngine.lastArchiveEntries.contains("data_ce"))

        // 仅数据归档在 Root 还原时应跳过 APK 安装，直接恢复 CE/DE 私有数据
        val restoreRes = repo.restoreArchive(
            archive = dataRecord,
            activeMode = BackupMode.ROOT,
            passphrase = null,
            onProgress = { _, _ -> }
        )
        assertTrue(restoreRes.message, restoreRes.success)
        assertEquals(0, fakeRoot.apkInstallCalls)
        assertTrue(fakeRoot.restoredCeDeUsers.contains(0 to "com.demo.scope"))

        val legacyEngine = FakeBackupNativeEngine(restoreEntries = listOf("apks/base.apk", "data_ce/state"))
        legacyEngine.lastManifestJson = ArchiveManifest(
            packageName = dataRecord.packageName,
            appName = dataRecord.appName,
            versionName = dataRecord.versionName,
            versionCode = 20L,
            backupMode = BackupMode.ROOT,
            compressionLevel = CompressionLevel.BALANCED,
            encrypted = false,
            createdAtEpochMs = dataRecord.createdAtEpochMs,
            apkEntryNames = emptyList(),
            includesPrivateData = true,
            includesApk = false
        ).toJsonString()
        val legacyRepo = BackupPipelineRepository(
            workCacheDir = workCache,
            nativeEngine = legacyEngine,
            rootShellHelper = fakeRoot,
            catalogStore = catalogStore
        )
        val legacyRestore = legacyRepo.restoreArchive(
            archive = dataRecord.copy(id = "legacy_manifest_underreports_apk"),
            activeMode = BackupMode.ROOT,
            passphrase = null,
            onProgress = { _, _ -> }
        )
        assertTrue(legacyRestore.message, legacyRestore.success)
        assertTrue(legacyRestore.message.contains("APK 已安装"))
        assertEquals(1, fakeRoot.apkInstallCalls)

        // 3. 仅本体备份
        val stagedCountBefore = fakeRoot.batchedStagedUsers.size
        val apkOnlyOutcome = repo.backupSingleApp(
            app = app,
            index = 1,
            totalApps = 1,
            settings = rootSettings,
            effectivePassphrase = null,
            cancelFlagFile = cancelFlag,
            completedPackages = emptySet(),
            failedPackages = emptyMap(),
            scope = AppBackupScope(includeApk = true, includeData = false),
            onStateUpdate = {}
        )
        val apkRecord = apkOnlyOutcome.record
        assertNotNull(apkRecord)
        assertTrue(apkRecord!!.includesApk)
        assertFalse(apkRecord.includesPrivateData)
        assertTrue(fakeEngine.lastArchiveEntries.contains("apks/base.apk"))
        assertEquals(stagedCountBefore, fakeRoot.batchedStagedUsers.size)
    }

    /**
     * 验证 [BackupPipelineRepository.resolveIncrementalChain] 能够准确构造 `[base, inc1, inc2]` 有序增量还原链，
     * 并在遇到异常环引用时安全终止不死循环。
     */
    @Test
    fun resolveIncrementalChain_ordersBaseToTargetAndGuardsCycles() {
        val base = io.cratebackup.app.domain.ArchiveRecord(
            id = "base",
            packageName = "pkg.inc",
            appName = "增量测试",
            versionName = "1.0",
            backupMode = BackupMode.ROOT,
            archivePath = "/tmp/base.cbak",
            archiveSizeBytes = 1000L,
            blake3Hash = "h0",
            encrypted = false,
            createdAtEpochMs = 1000L,
            compressionLevel = CompressionLevel.BALANCED,
            isIncremental = false,
            parentArchiveId = null
        )
        val inc1 = base.copy(
            id = "inc1",
            archivePath = "/tmp/inc1.cbak",
            isIncremental = true,
            parentArchiveId = "base"
        )
        val inc2 = base.copy(
            id = "inc2",
            archivePath = "/tmp/inc2.cbak",
            isIncremental = true,
            parentArchiveId = "inc1"
        )

        val chain = BackupPipelineRepository.resolveIncrementalChain(inc2, listOf(inc2, base, inc1))
        assertEquals(listOf("base", "inc1", "inc2"), chain.map { it.id })

        // 构造环路并确认不会死循环
        val cyclicA = base.copy(id = "cycA", isIncremental = true, parentArchiveId = "cycB")
        val cyclicB = base.copy(id = "cycB", isIncremental = true, parentArchiveId = "cycA")
        val cyclicChain = BackupPipelineRepository.resolveIncrementalChain(cyclicA, listOf(cyclicA, cyclicB))
        assertEquals(2, cyclicChain.size)
    }

    /**
     * 验证 [AppSortField] / [SortDirection] 默认排序状态与两轮连续增量备份的 `indexPath` + `parentArchiveId` 链接行为。
     */
    @Test
    fun sortEnumsAndTwoRunIncrementalBackup_chainIndexAndParentCorrectly() = runTest {
        assertEquals("按大小", AppSortField.SIZE.label)
        assertEquals("按名称", AppSortField.NAME.label)
        assertEquals("降序", SortDirection.DESC.label)
        assertEquals("升序", SortDirection.ASC.label)
        val defaultState = CrateBackupUiState()
        assertEquals(AppSortField.SIZE, defaultState.sortField)
        assertEquals(SortDirection.DESC, defaultState.sortDirection)

        val fakeApk = tempFolder.newFile("inc_app.apk").apply { writeBytes(ByteArray(128)) }
        val outputDir = tempFolder.newFolder("out_inc_two")
        val workCache = tempFolder.newFolder("work_inc_two")
        val catalogStore = ArchiveCatalogStore(File(tempFolder.root, "catalog_inc_two.json"))
        val cancelFlag = File(tempFolder.root, "cancel_inc_two.flag")

        val fakeEngine = FakeBackupNativeEngine()
        val repo = BackupPipelineRepository(
            workCacheDir = workCache,
            nativeEngine = fakeEngine,
            rootShellHelper = RootShellHelper(),
            catalogStore = catalogStore
        )
        val app = AppItem(
            packageName = "com.inc.two",
            appName = "两轮增量",
            versionName = "1.0",
            versionCode = 10L,
            apkPaths = listOf(fakeApk.absolutePath),
            estimatedSizeBytes = 128L,
            isSystemApp = false,
            accentColors = AppIconPaletteExtractor.DEFAULT_ACRYLIC_PALETTE,
            apkSizeBytes = 128L,
            dataSizeBytes = 0L
        )
        val settings = BackupSettings(
            oobeCompleted = true,
            mode = BackupMode.NON_ROOT,
            backupDirPath = outputDir.absolutePath,
            incrementalEnabled = true
        )

        // 第一轮：无基线索引 -> 生成全量基线并落盘 indexPath
        val run1 = repo.backupSingleApp(
            app = app,
            index = 1,
            totalApps = 1,
            settings = settings,
            effectivePassphrase = null,
            cancelFlagFile = cancelFlag,
            completedPackages = emptySet(),
            failedPackages = emptyMap(),
            onStateUpdate = {}
        )
        val rec1 = run1.record
        assertNotNull(rec1)
        assertFalse(rec1!!.isIncremental)
        assertNotNull(rec1.indexPath)
        assertTrue(File(rec1.indexPath!!).exists())

        // 第二轮：自动命中第一轮的 indexPath -> 生成增量包并链接 parentArchiveId
        val run2 = repo.backupSingleApp(
            app = app,
            index = 1,
            totalApps = 1,
            settings = settings,
            effectivePassphrase = null,
            cancelFlagFile = cancelFlag,
            completedPackages = emptySet(),
            failedPackages = emptyMap(),
            onStateUpdate = {}
        )
        val rec2 = run2.record
        assertNotNull(rec2)
        assertTrue(rec2!!.isIncremental)
        assertEquals(rec1.id, rec2.parentArchiveId)
        assertEquals(12, rec2.skippedFilesCount)
        assertNotNull(rec2.indexPath)
    }

    /**
     * 验证锁定防误删保护：[BackupPipelineRepository.deleteArchive] 拒绝删除 `isLocked = true` 的归档文件与索引记录，
     * 并验证 [BackupMode.SHIZUKU] 枚举可用。
     */
    @Test
    fun lockedArchiveDeleteGuard_preservesFileAndCatalogRecord() = runTest {
        assertTrue(BackupMode.entries.contains(BackupMode.SHIZUKU))

        val archiveFile = tempFolder.newFile("locked_snap.cbak").apply { writeBytes(ByteArray(64)) }
        val catalogStore = ArchiveCatalogStore(File(tempFolder.root, "catalog_lock.json"))
        val repo = BackupPipelineRepository(
            workCacheDir = tempFolder.newFolder("work_lock"),
            nativeEngine = FakeBackupNativeEngine(),
            rootShellHelper = RootShellHelper(),
            catalogStore = catalogStore
        )
        val locked = io.cratebackup.app.domain.ArchiveRecord(
            id = "u0_locked_1",
            packageName = "com.locked.app",
            appName = "重要留档",
            versionName = "1.0",
            backupMode = BackupMode.ROOT,
            archivePath = archiveFile.absolutePath,
            archiveSizeBytes = 64L,
            blake3Hash = "h_lock",
            encrypted = false,
            createdAtEpochMs = 1000L,
            compressionLevel = CompressionLevel.BALANCED,
            note = "刷机前留档",
            isLocked = true
        )
        catalogStore.upsertRecord(locked)

        val afterDeleteAttempt = repo.deleteArchive(locked)
        assertTrue(archiveFile.exists())
        assertEquals(1, afterDeleteAttempt.size)
        assertEquals("u0_locked_1", afterDeleteAttempt.first().id)
    }

    /**
     * 验证局域网配对二维码载荷 [QrCodeHelper.encodePairingUri] 与 [QrCodeHelper.decodePairingUri] 的 UTF-8 编解码往返及非法串拦截。
     */
    @Test
    fun qrPairingUri_utf8RoundTripAndInvalidGuard() {
        val original = QrPairingPayload(
            host = "192.168.31.88",
            port = 45872,
            code = "642819",
            name = "小米 15 Pro"
        )
        val uri = QrCodeHelper.encodePairingUri(original)
        assertTrue(uri.startsWith("cratebackup://pair?"))
        val decoded = QrCodeHelper.decodePairingUri(uri)
        assertEquals(original, decoded)
        assertEquals(null, QrCodeHelper.decodePairingUri("https://example.com/not-crate"))
        assertEquals(null, QrCodeHelper.decodePairingUri("cratebackup://pair?host=&port=99999&code=1"))
    }

    /**
     * 验证像素调色板提取器能从多色图标像素中抽取出 3~4 个具区分度的高亮色，并对纯灰图安全回落。
     */
    @Test
    fun appIconPaletteExtractor_extractsDistinctColorsAndFallsBackOnBlank() {
        val pixels = IntArray(40) { idx ->
            when {
                idx < 15 -> 0xFFFF5533.toInt()
                idx < 28 -> 0xFF22CC88.toInt()
                else -> 0xFF3388FF.toInt()
            }
        }
        val colors = AppIconPaletteExtractor.extractFromPixels(pixels)
        assertTrue(colors.size in 3..4)

        val blankFallback = AppIconPaletteExtractor.extractFromPixels(IntArray(16) { 0x00000000 })
        assertEquals(AppIconPaletteExtractor.DEFAULT_ACRYLIC_PALETTE, blankFallback)
    }

    /**
     * 验证旧清单多报 DE、外置目录及 APK 时，实际解出的 CE 仍通过事务提交，避免遗漏可用的私有数据。
     */
    @Test
    fun rootRestore_keepsAvailableCeWhenOtherDeclaredEntriesAreAbsent() = runTest {
        val (outcome, shell) = restorePartialRootPayload("data_ce/shared_prefs/settings.xml")
        assertTrue(outcome.message, outcome.success)
        assertEquals(0, shell.apkInstallCalls)
        assertEquals(listOf("recover", "apply", "commit"), shell.transactionActions)
        assertEquals(listOf(0 to "com.example.partial"), shell.restoredCeDeUsers)
        assertEquals(setOf("ce"), shell.committedPartitions)
    }

    /**
     * 验证旧清单多报数据分区及拆分 APK 时，仍安装实际存在的本体，防止缺少可选条目拦截安装。
     */
    @Test
    fun rootRestore_installsAvailableApkWhenDeclaredDataAndSplitAreAbsent() = runTest {
        val (outcome, shell) = restorePartialRootPayload("apks/base.apk")
        assertTrue(outcome.message, outcome.success)
        assertEquals(1, shell.apkInstallCalls)
        assertEquals(listOf("base.apk"), shell.installedApkNames)
        assertEquals(listOf("recover"), shell.transactionActions)
        assertTrue(shell.restoredCeDeUsers.isEmpty())
    }

    /**
     * 验证只有清单而没有 APK 或应用数据的归档在接触目标应用前失败，防止误报恢复成功。
     */
    @Test
    fun rootRestore_rejectsManifestWithoutPayloadBeforeTouchingApplication() = runTest {
        val (outcome, shell) = restorePartialRootPayload()
        assertFalse(outcome.success)
        assertEquals("归档中没有可恢复的 APK 或应用数据", outcome.message)
        assertEquals(0, shell.apkInstallCalls)
        assertTrue(shell.transactionActions.isEmpty())
    }

    /**
     * 通过真实恢复入口模拟旧清单与解包结果的差异。校验与解包返回相同应用身份，文件仅写入测试临时目录。
     *
     * @param entries 本次模拟实际解出的相对文件路径，空列表表示仅有清单。
     * @return 挂起等待恢复完成后返回结果及该用例独占的 Root 替身，供断言安装和事务行为。
     */
    private suspend fun restorePartialRootPayload(vararg entries: String): Pair<RestoreOutcome, FakeRootShellHelper> {
        val archive = tempFolder.newFile("partial.cbak").apply { writeBytes(ByteArray(32)) }
        val manifest = ArchiveManifest(
            packageName = "com.example.partial",
            appName = "部分归档",
            versionName = "1.0",
            versionCode = 1L,
            backupMode = BackupMode.ROOT,
            compressionLevel = CompressionLevel.BALANCED,
            encrypted = false,
            createdAtEpochMs = 1000L,
            apkEntryNames = listOf("base.apk", "split_config.apk"),
            includesPrivateData = true,
            includesDeviceEncryptedData = true,
            includesExternalData = true
        )
        val record = ArchiveRecord(
            id = "partial",
            packageName = manifest.packageName,
            appName = manifest.appName,
            versionName = manifest.versionName,
            backupMode = manifest.backupMode,
            archivePath = archive.absolutePath,
            archiveSizeBytes = archive.length(),
            blake3Hash = "blake3_fake_hash_001",
            encrypted = manifest.encrypted,
            createdAtEpochMs = manifest.createdAtEpochMs,
            compressionLevel = manifest.compressionLevel
        )
        val shell = FakeRootShellHelper()
        val repo = BackupPipelineRepository(
            workCacheDir = tempFolder.newFolder("work_partial"),
            nativeEngine = FakeBackupNativeEngine(entries.toList()).apply { lastManifestJson = manifest.toJsonString() },
            rootShellHelper = shell,
            catalogStore = ArchiveCatalogStore(File(tempFolder.root, "catalog_partial.json"))
        )
        return repo.restoreArchive(record, BackupMode.ROOT, passphrase = null) { _, _ -> } to shell
    }

    /**
     * 验证 CDC 去重仓目录解析严格要求祖父目录名等于 `cdc_vault`，且还原异常路径会拒绝非法路径而不触碰 Root 复制。
     *
     * 回归风险：防止篡改的快照路径将任意系统或用户目录当作去重仓复制。
     */
    @Test
    fun resolveCdcVaultDir_validatesGrandparentNameAndRestoreRejectsInvalidPath() = runTest {
        val validVault = BackupPipelineRepository.resolveCdcVaultDir(
            "/storage/emulated/0/CrateBackup/cdc_vault/snapshots/snap_01.json"
        )
        assertEquals("cdc_vault", validVault?.name)
        assertNull(
            BackupPipelineRepository.resolveCdcVaultDir(
                "/storage/emulated/0/not_vault/snapshots/snap_01.json"
            )
        )

        val fakeSnap = tempFolder.newFile("snap_invalid.json").apply { writeText("{}", Charsets.UTF_8) }
        val fakeRoot = FakeRootShellHelper()
        val repo = BackupPipelineRepository(
            workCacheDir = tempFolder.newFolder("work_invalid_cdc"),
            nativeEngine = FakeBackupNativeEngine(),
            rootShellHelper = fakeRoot,
            catalogStore = ArchiveCatalogStore(File(tempFolder.root, "catalog_invalid_cdc.json"))
        )
        val record = io.cratebackup.app.domain.ArchiveRecord(
            id = "cdc_invalid",
            packageName = "com.example.cdc",
            appName = "非法快照",
            versionName = "1.0",
            backupMode = BackupMode.ROOT,
            archivePath = fakeSnap.absolutePath,
            archiveSizeBytes = fakeSnap.length(),
            blake3Hash = "h_cdc",
            encrypted = false,
            createdAtEpochMs = 1000L,
            compressionLevel = CompressionLevel.BALANCED,
            isCdcSnapshot = true
        )

        val outcome = repo.restoreArchive(
            archive = record,
            activeMode = BackupMode.ROOT,
            passphrase = null,
            onProgress = { _, _ -> }
        )
        assertFalse(outcome.success)
        assertTrue(outcome.message.contains("cdc_vault"))
    }

    /**
     * 验证 `restoreArchive` 在下游抛出 [CancellationException] 时必须原样重抛并清理工作目录，
     * 防止协程取消被吞掉并误报为普通失败结果。
     */
    @Test
    fun restoreArchive_rethrowsCancellationExceptionAndCleansWorkDir() = runTest {
        val fakeArchive = tempFolder.newFile("cancel_restore.cbak").apply { writeBytes(ByteArray(32)) }
        val workCache = tempFolder.newFolder("work_cancel_restore")
        val engine = FakeBackupNativeEngine().apply {
            lastManifestJson = ArchiveManifest(
                packageName = "com.example.cancel",
                appName = "取消还原测试",
                versionName = "1.0",
                versionCode = 1L,
                backupMode = BackupMode.ROOT,
                compressionLevel = CompressionLevel.BALANCED,
                encrypted = false,
                createdAtEpochMs = 1000L,
                apkEntryNames = listOf("base.apk"),
                includesPrivateData = true
            ).toJsonString()
        }
        val fakeRoot = FakeRootShellHelper(throwCancelOnRestore = true)
        val repo = BackupPipelineRepository(
            workCacheDir = workCache,
            nativeEngine = engine,
            rootShellHelper = fakeRoot,
            catalogStore = ArchiveCatalogStore(File(tempFolder.root, "catalog_cancel_restore.json"))
        )
        val record = io.cratebackup.app.domain.ArchiveRecord(
            id = "u0_cancel_restore",
            packageName = "com.example.cancel",
            appName = "取消还原测试",
            versionName = "1.0",
            backupMode = BackupMode.ROOT,
            archivePath = fakeArchive.absolutePath,
            archiveSizeBytes = 32L,
            blake3Hash = "h_cancel",
            encrypted = false,
            createdAtEpochMs = 1000L,
            compressionLevel = CompressionLevel.BALANCED
        )

        var caughtCancellation = false
        try {
            repo.restoreArchive(
                archive = record,
                activeMode = BackupMode.ROOT,
                passphrase = null,
                onProgress = { _, _ -> }
            )
        } catch (_: CancellationException) {
            caughtCancellation = true
        }

        assertTrue("restoreArchive 必须向上重抛 CancellationException", caughtCancellation)
        assertEquals(listOf("recover", "apply", "recover"), fakeRoot.transactionActions)
        assertTrue("取消后必须清理还原临时目录与取消标记", workCache.listFiles().orEmpty().isEmpty())
    }

    /**
     * 每个 JVM 用例独占一个替身原生引擎，使用临时目录模拟解包，允许实际文件和清单声明分别设置。
     * @property restoreEntries 测试指定的相对文件路径，默认模拟含本体和 CE、DE 数据的归档。
     */
    private class FakeBackupNativeEngine(
        private val restoreEntries: List<String> = listOf("apks/base.apk", "data_ce/state", "data_de/state")
    ) : BackupNativeEngine {

        /**
         * 记录最近一次打包传入的归档条目名称列表，便于断言 CE/DE/meta 是否被采集。
         */
        var lastArchiveEntries: List<String> = emptyList()

        /** 最近一次归档打包收到的清单 JSON，用于验证流水线传入元数据。 */
        var lastManifestJson: String? = null

        /**
         * 返回测试替身引擎版本标识。
         *
         * @return 固定测试版本串。
         */
        override fun engineVersion(): String = "cratebackup-core test-fake"

        /**
         * 模拟打包写入归档文件并触发 16/32/64 分片进度回调。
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
            lastArchiveEntries = archiveEntries
            lastManifestJson = manifestJson
            val outFile = File(outputPath)
            outFile.parentFile?.mkdirs()
            outFile.writeText("FAKE_CBK1_ARCHIVE:$manifestJson", Charsets.UTF_8)
            callback.onProgress(16, 64, 160L, 640L, 1024L)
            callback.onProgress(32, 64, 320L, 640L, 2048L)
            callback.onProgress(64, 64, 640L, 640L, 4096L)
            return NativeCreateBackupResult(
                ok = true,
                archivePath = outFile.absolutePath,
                archiveSize = outFile.length(),
                blake3 = "blake3_fake_hash_001",
                encrypted = !passphrase.isNullOrEmpty(),
                filesCount = sourcePaths.size,
                elapsedMs = 15L
            )
        }

        override fun createIncrementalBackup(
            manifestJson: String,
            sourcePaths: List<String>,
            archiveEntries: List<String>,
            baseIndexPath: String?,
            outputPath: String,
            indexOutputPath: String,
            compressionLevel: Int,
            passphrase: String?,
            cancelFlagPath: String,
            callback: BackupProgressCallback
        ): IncrementalBackupResult {
            val outFile = File(outputPath).apply {
                parentFile?.mkdirs()
                writeText("FAKE_INC:$manifestJson", Charsets.UTF_8)
            }
            File(indexOutputPath).apply {
                parentFile?.mkdirs()
                writeText("""{"schema_version":1,"entries":[]}""", Charsets.UTF_8)
            }
            val isInc = !baseIndexPath.isNullOrBlank() && File(baseIndexPath).exists()
            callback.onProgress(64, 64, 128L, 128L, 4096L)
            return IncrementalBackupResult(
                ok = true,
                archivePath = outFile.absolutePath,
                archiveSize = outFile.length(),
                blake3 = if (isInc) "blake3_inc_2" else "blake3_base_1",
                encrypted = !passphrase.isNullOrEmpty(),
                filesCount = if (isInc) 1 else 13,
                skippedFiles = if (isInc) 12 else 0,
                totalScannedFiles = 13,
                savedBytes = if (isInc) 1024L else 0L,
                elapsedMs = 10L,
                avgSpeedBytesPerSec = 4096L,
                isIncremental = isInc
            )
        }

        /**
         * 模拟校验归档文件并返回有效状态。
         */
        override fun verifyArchive(
            archivePath: String,
            expectedBlake3: String?,
            passphrase: String?
        ): NativeVerifyArchiveResult {
            return NativeVerifyArchiveResult(
                ok = true,
                valid = true,
                actualBlake3 = expectedBlake3 ?: "blake3_fake_hash_001",
                manifestJson = lastManifestJson,
                encrypted = !passphrase.isNullOrEmpty()
            )
        }

        /**
         * 在调用线程写出指定文件与清单，文件异常直接交给测试。进度回调在全部写入后同步触发。
         * @param archivePath 模拟归档路径，内容由夹具提供。
         * @param targetDir 测试独占的解包目标目录。
         * @param passphrase 可选口令，替身不解密。
         * @param cancelFlagPath 取消标志路径，取消由事务替身模拟。
         * @param callback 接收模拟完成进度。
         * @return 包含清单和实际模拟文件数量的成功结果。
         */
        override fun restoreBackup(
            archivePath: String,
            targetDir: String,
            passphrase: String?,
            cancelFlagPath: String,
            callback: BackupProgressCallback
        ): NativeRestoreBackupResult {
            restoreEntries.forEach { entry ->
                val file = File(targetDir, entry)
                file.parentFile?.mkdirs()
                file.writeBytes(ByteArray(32))
            }
            val manifest = lastManifestJson ?: ArchiveManifest(
                packageName = "io.restore.app",
                appName = "还原测试",
                versionName = "3.0",
                versionCode = 30L,
                backupMode = BackupMode.NON_ROOT,
                compressionLevel = CompressionLevel.BALANCED,
                encrypted = false,
                createdAtEpochMs = 0L,
                apkEntryNames = listOf("base.apk"),
                includesPrivateData = false
            ).toJsonString()
            File(targetDir, "manifest.json").writeText(manifest, Charsets.UTF_8)
            val payloadBytes = 32L * restoreEntries.size
            callback.onProgress(64, 64, payloadBytes, payloadBytes, 1024L)
            return NativeRestoreBackupResult(
                ok = true,
                filesRestored = restoreEntries.size,
                bytesRestored = payloadBytes,
                manifestJson = manifest,
                elapsedMs = 10L
            )
        }
    }

    /**
     * 用于验证 Root 多用户备份与系统应用还原容错的替身 [RootShellHelper]。
     *
     * @property failApkInstall 是否模拟系统应用 `pm install` 失败。
     * @property throwCancelOnRestore 是否在事务应用阶段抛出取消异常，验证回滚和临时目录清理。
     */
    private class FakeRootShellHelper(
        private val failApkInstall: Boolean = false,
        private val throwCancelOnRestore: Boolean = false
    ) : RootShellHelper() {

        /**
         * 记录已执行单次批处理暂存 `stageAllBackupDataBatched` 的 `(userId, packageName)` 列表。
         */
        val batchedStagedUsers = mutableListOf<Pair<Int, String>>()

        /** 记录通过事务提交 CE 或 DE 数据的用户和应用标识。 */
        val restoredCeDeUsers = mutableListOf<Pair<Int, String>>()

        /** 记录本用例内恢复事务调用顺序。该替身由单项恢复用例独占。 */
        val transactionActions = mutableListOf<String>()

        /** 保存已应用但尚未提交的分区，回滚时清除，对应设备的事务暂存。 */
        private val pendingPartitions = mutableMapOf<Pair<Int, String>, Set<String>>()

        /** 保存已提交的分区名，用于断言只恢复实际解出的内容。 */
        val committedPartitions = mutableSetOf<String>()

        /**
         * 记录已重新授予的运行时权限列表。
         */
        val regrantedPermissions = mutableListOf<String>()

        /**
         * 模拟单次批处理暂存，直接写入测试用 CE/DE 样本文件并返回预置元信息。
         */
        override suspend fun stageAllBackupDataBatched(
            userId: Int,
            packageName: String,
            stagingRootDir: File,
            callerUid: Int,
            cancelCheck: (() -> Boolean)?,
            onStageUpdate: ((String) -> Unit)?
        ): BatchedRootStageResult {
            onStageUpdate?.invoke("正在暂存应用私有数据 (CE)")
            batchedStagedUsers.add(userId to packageName)
            val ceDir = File(stagingRootDir, "data_ce").apply { mkdirs() }
            File(ceDir, "shared_prefs.xml").writeText("<map/>", Charsets.UTF_8)
            val deDir = File(stagingRootDir, "data_de").apply { mkdirs() }
            File(deDir, "de_state.bin").writeBytes(ByteArray(8))
            return BatchedRootStageResult(
                hasCe = true,
                hasDe = true,
                external = ExternalStageResult(),
                grantedPermissions = listOf("android.permission.POST_NOTIFICATIONS"),
                plaintextSsaid = "feedface12345678"
            )
        }

        /**
         * 记录 `installApksAsRoot` 被调用的次数，便于断言仅数据归档还原时跳过 APK 安装。
         */
        var apkInstallCalls: Int = 0

        /** 记录交给包管理器的实际文件名，用于确认缺少拆分包时仅提交存在的 APK。 */
        var installedApkNames: List<String> = emptyList()
            private set

        /**
         * 记录测试提交的安装请求，并模拟系统应用拒绝降级或正常安装。
         * @param userId 本次安装的 Android 用户。
         * @param apkFiles 实际解包并选中安装的 APK 文件。
         * @return 按夹具设置返回命令结果，不启动真实进程。
         */
        override suspend fun installApksAsRoot(userId: Int, apkFiles: List<File>): ShellCommandResult {
            apkInstallCalls++
            installedApkNames = apkFiles.map { it.name }
            return if (failApkInstall) {
                ShellCommandResult(1, "", "INSTALL_FAILED_VERSION_DOWNGRADE")
            } else {
                ShellCommandResult(0, "Success", "")
            }
        }

        /**
         * 模拟同一次恢复的事务准备、提交和回滚，在调用线程更新测试内存状态。
         * @param command 事务层生成的 Root 命令，未知命令直接导致测试失败。
         * @param timeoutMs 命令超时预算，替身不等待真实进程。
         * @param cancelCheck 应用阶段用于检查取消的回调，替身可在应用阶段主动抛出取消异常。
         * @param onStdoutLine 输出回调，替身直接返回命令结果。
         * @return 已模拟完成阶段的成功命令结果。
         */
        override suspend fun execSu(
            command: String,
            timeoutMs: Long,
            cancelCheck: (() -> Boolean)?,
            onStdoutLine: ((String) -> Unit)?
        ): ShellCommandResult {
            // 仅拦截事务脚本。其他测试用 Root 命令由旧夹具视为成功，避免 JVM 测试触碰真实 su。
            if (!command.contains("action=")) return ShellCommandResult(0, "", "")
            val lines = command.lines().map { it.trim() }
            assertEquals("未预期的 Root 命令", "umask 077", lines.firstOrNull()?.trim())
            val userId = lines.single { it.startsWith("user=") }.substringAfter('=').toInt()
            val packageName = lines.single { it.startsWith("pkg=") }.substringAfter('=').trim('\'')
            val action = lines.single { it.startsWith("action=") }.substringAfter('=')
            val target = userId to packageName
            transactionActions.add(action)
            when (action) {
                "recover" -> pendingPartitions.remove(target)
                "apply" -> {
                    val partitions = lines.filter { it.startsWith("prepare ") }
                        .map { it.substringAfter(' ').substringBefore(' ') }
                        .toSet()
                    assertTrue("事务必须暂存受支持的分区", partitions.isNotEmpty())
                    assertTrue(setOf("ce", "de", "data", "obb", "media").containsAll(partitions))
                    assertNull("同一应用不得有尚未提交的事务", pendingPartitions.put(target, partitions))
                    if (throwCancelOnRestore) throw CancellationException("模拟应用数据切换时取消")
                }
                "commit" -> {
                    val partitions = pendingPartitions.remove(target)
                        ?: throw AssertionError("提交前必须先暂存应用数据")
                    committedPartitions.addAll(partitions)
                    if ("ce" in partitions || "de" in partitions) restoredCeDeUsers.add(target)
                }
                else -> throw AssertionError("未预期的恢复事务阶段")
            }
            return ShellCommandResult(0, "", "")
        }

        override suspend fun regrantRuntimePermissions(
            userId: Int,
            packageName: String,
            permissions: List<String>
        ): ShellCommandResult {
            regrantedPermissions.addAll(permissions)
            return ShellCommandResult(0, "", "")
        }
    }
}
