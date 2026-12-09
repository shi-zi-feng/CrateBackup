package io.cratebackup.app

import io.cratebackup.app.data.AppIconPaletteExtractor
import io.cratebackup.app.data.ArchiveCatalogStore
import io.cratebackup.app.data.BackupPipelineRepository
import io.cratebackup.app.data.ExternalStageResult
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.data.ShellCommandResult
import io.cratebackup.app.data.StagePacingConfig
import io.cratebackup.app.domain.AppCategory
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.ArchiveManifest
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.BackupStage
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.nativebridge.BackupNativeEngine
import io.cratebackup.app.nativebridge.BackupProgressCallback
import io.cratebackup.app.nativebridge.NativeCreateBackupResult
import io.cratebackup.app.nativebridge.NativeRestoreBackupResult
import io.cratebackup.app.nativebridge.NativeVerifyArchiveResult
import io.cratebackup.app.viewmodel.CrateBackupViewModel
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
     * 验证备份单应用时阶段严格按 `SCANNING -> SLICING -> PACKING_BOX -> SEALING -> DISPATCHING` 推进，
     * 并正确落盘归档索引记录。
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
                BackupStage.SLICING,
                BackupStage.PACKING_BOX,
                BackupStage.SEALING,
                BackupStage.DISPATCHING
            ),
            observedStages
        )

        val saved = catalogStore.loadRecords(pruneMissing = true)
        assertEquals(1, saved.size)
        assertEquals("blake3_fake_hash_001", saved.first().blake3Hash)
        assertEquals(VerifyState.VALID, saved.first().verifiedState)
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
            onStateUpdate = {}
        )

        val record = backupOutcome.record
        assertNotNull(record)
        assertTrue(fakeRoot.forceStoppedUsers.contains(999 to "com.miui.notes"))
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
        assertTrue(restoreOutcome.success)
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
     * 验证校验与非 Root 还原流程：归档解包后能正确定位 `base.apk` 并调用系统安装器回调。
     */
    @Test
    fun verifyAndNonRootRestore_launchesInstallerWithUnpackedApk() = runTest {
        val fakeApk = tempFolder.newFile("restore_src.apk").apply { writeBytes(ByteArray(64)) }
        val outputDir = tempFolder.newFolder("out_restore")
        val workCache = tempFolder.newFolder("work_restore")
        val catalogStore = ArchiveCatalogStore(File(tempFolder.root, "catalog_restore.json"))
        val cancelFlag = File(tempFolder.root, "cancel_restore.flag")

        var launchedApk: File? = null
        val repo = BackupPipelineRepository(
            workCacheDir = workCache,
            nativeEngine = FakeBackupNativeEngine(),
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
     * 用于 JVM 单元测试的纯内存/文件替身原生引擎实现。
     */
    private class FakeBackupNativeEngine : BackupNativeEngine {

        /**
         * 记录最近一次打包传入的归档条目名称列表，便于断言 CE/DE/meta 是否被采集。
         */
        var lastArchiveEntries: List<String> = emptyList()

        private var lastManifestJson: String? = null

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
         * 模拟解包并在目标目录下生成 `apks/base.apk`、`data_ce`、`data_de` 与 `manifest.json`。
         */
        override fun restoreBackup(
            archivePath: String,
            targetDir: String,
            passphrase: String?,
            cancelFlagPath: String,
            callback: BackupProgressCallback
        ): NativeRestoreBackupResult {
            val apksDir = File(targetDir, "apks").apply { mkdirs() }
            File(apksDir, "base.apk").writeBytes(ByteArray(32))
            File(targetDir, "data_ce").apply { mkdirs() }
            File(targetDir, "data_de").apply { mkdirs() }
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
            callback.onProgress(64, 64, 32L, 32L, 1024L)
            return NativeRestoreBackupResult(
                ok = true,
                filesRestored = 3,
                bytesRestored = 64L,
                manifestJson = manifest,
                elapsedMs = 10L
            )
        }
    }

    /**
     * 用于验证 Root 多用户备份与系统应用还原容错的替身 [RootShellHelper]。
     *
     * @property failApkInstall 是否模拟系统应用 `pm install` 失败。
     */
    private class FakeRootShellHelper(
        private val failApkInstall: Boolean = false
    ) : RootShellHelper() {

        /**
         * 记录已执行 `forceStopPackage` 的 `(userId, packageName)` 列表。
         */
        val forceStoppedUsers = mutableListOf<Pair<Int, String>>()

        /**
         * 记录已执行 `restorePrivateDataCeAndDe` 的 `(userId, packageName)` 列表。
         */
        val restoredCeDeUsers = mutableListOf<Pair<Int, String>>()

        /**
         * 记录已重新授予的运行时权限列表。
         */
        val regrantedPermissions = mutableListOf<String>()

        override suspend fun forceStopPackage(userId: Int, packageName: String): ShellCommandResult {
            forceStoppedUsers.add(userId to packageName)
            return ShellCommandResult(0, "", "")
        }

        override suspend fun stagePrivateDataCe(
            userId: Int,
            packageName: String,
            stagingDestDir: File,
            callerUid: Int
        ): Boolean {
            stagingDestDir.mkdirs()
            File(stagingDestDir, "shared_prefs.xml").writeText("<map/>", Charsets.UTF_8)
            return true
        }

        override suspend fun stagePrivateDataDe(
            userId: Int,
            packageName: String,
            stagingDestDir: File,
            callerUid: Int
        ): Boolean {
            stagingDestDir.mkdirs()
            File(stagingDestDir, "de_state.bin").writeBytes(ByteArray(8))
            return true
        }

        override suspend fun stageExternalMediaDirs(
            userId: Int,
            packageName: String,
            stagingRootDir: File,
            callerUid: Int
        ): ExternalStageResult = ExternalStageResult()

        override suspend fun queryGrantedRuntimePermissions(
            userId: Int,
            packageName: String
        ): List<String> = listOf("android.permission.POST_NOTIFICATIONS")

        override suspend fun readPlaintextSsaidOrNull(userId: Int, packageName: String): String = "feedface12345678"

        override suspend fun installApksAsRoot(userId: Int, apkFiles: List<File>): ShellCommandResult {
            return if (failApkInstall) {
                ShellCommandResult(1, "", "INSTALL_FAILED_VERSION_DOWNGRADE")
            } else {
                ShellCommandResult(0, "Success", "")
            }
        }

        override suspend fun restorePrivateDataCeAndDe(
            userId: Int,
            packageName: String,
            unpackedCeDir: File?,
            unpackedDeDir: File?
        ): ShellCommandResult {
            restoredCeDeUsers.add(userId to packageName)
            return ShellCommandResult(0, "", "")
        }

        override suspend fun restoreExternalMediaDirs(
            userId: Int,
            packageName: String,
            unpackedRootDir: File
        ): ShellCommandResult = ShellCommandResult(0, "", "")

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
