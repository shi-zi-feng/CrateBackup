package io.cratebackup.app

import io.cratebackup.app.data.ArchiveCatalogStore
import io.cratebackup.app.domain.ArchiveManifest
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.viewmodel.CrateBackupViewModel
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [ArchiveManifest] 与 [ArchiveCatalogStore] 的 UTF-8 序列化及落盘持久化单元测试。
 *
 * 重点覆盖中文应用名、多用户分身标签、系统应用标志、登录态元信息（运行时权限与明文 SSAID）
 * 序列化往返、原子替换写入、缺失文件自动裁剪与校验状态更新回归风险。
 */
class ArchiveManifestAndCatalogTest {

    /**
     * JUnit 临时目录规则，确保每次测试均在隔离目录内执行并在结束后自动回收。
     */
    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 验证包含中文应用名、分身空间、登录态元信息（权限与 SSAID）、Split APK 和可移植备份批次的清单 JSON 往返完全一致，
     * 防止归档跨设备传输后丢失同批归组信息。
     */
    @Test
    fun archiveManifest_utf8RoundTripWithLoginMeta_preservesAllFields() {
        val original = ArchiveManifest(
            schemaVersion = 2,
            packageName = "com.example.shop",
            appName = "纸箱工坊·分身测试",
            versionName = "2.4.1-beta",
            versionCode = 20401L,
            backupMode = BackupMode.ROOT,
            compressionLevel = CompressionLevel.ULTRA,
            encrypted = true,
            createdAtEpochMs = 1_735_000_000_000L,
            apkEntryNames = listOf("base.apk", "split_config.arm64_v8a.apk"),
            includesPrivateData = true,
            includesDeviceEncryptedData = true,
            includesExternalData = true,
            userId = 999,
            userLabel = "分身 #999",
            isSystemApp = false,
            preservesLoginMeta = true,
            grantedPermissions = listOf(
                "android.permission.CAMERA",
                "android.permission.POST_NOTIFICATIONS"
            ),
            ssaid = "0123456789abcdef",
            sessionId = "batch_portable_1735000000000",
            sessionLabel = "2024-12-24 18:13 备份"
        )

        val json = original.toJsonString()
        val parsed = ArchiveManifest.fromJsonString(json)

        assertNotNull(parsed)
        assertEquals(original, parsed)
    }

    /**
     * 验证缺少包名或格式损坏的 JSON 文本会安全返回 `null`。
     */
    @Test
    fun archiveManifest_invalidJson_returnsNull() {
        assertNull(ArchiveManifest.fromJsonString("{}"))
        assertNull(ArchiveManifest.fromJsonString("not-json"))
    }

    /** 确认旧版归档清单缺少可移植批次字段时仍可读取，并回落为空批次元数据。 */
    @Test
    fun archiveManifest_withoutPortableSessionFields_usesEmptyDefaults() {
        val parsed = ArchiveManifest.fromJsonString(
            """{"schemaVersion":2,"packageName":"com.example.legacy"}"""
        )

        assertNotNull(parsed)
        assertEquals("", parsed?.sessionId)
        assertEquals("", parsed?.sessionLabel)
    }

    /**
     * 验证 [ArchiveCatalogStore] 支持多用户/登录态字段的新增、倒序加载、校验状态更新与删除，且严格使用 UTF-8。
     */
    @Test
    fun catalogStore_upsertUpdateAndDelete_persistsMultiUserAndLoginMetaInUtf8() = runTest {
        val indexFile = File(tempFolder.root, "catalog.json")
        val archiveFile1 = tempFolder.newFile("app1.cbak")
        val archiveFile2 = tempFolder.newFile("app2.cbak")
        val store = ArchiveCatalogStore(indexFile)

        val rec1 = ArchiveRecord(
            id = "u0_pkg.a_100",
            packageName = "pkg.a",
            appName = "应用甲",
            versionName = "1.0",
            backupMode = BackupMode.NON_ROOT,
            archivePath = archiveFile1.absolutePath,
            archiveSizeBytes = 1024L,
            blake3Hash = "aaaa",
            encrypted = false,
            createdAtEpochMs = 1000L,
            compressionLevel = CompressionLevel.FAST,
            userId = 0,
            userLabel = "主空间",
            isSystemApp = false,
            includesPrivateData = false,
            preservesLoginMeta = false
        )
        val rec2 = rec1.copy(
            id = "u999_pkg.b_200",
            packageName = "pkg.b",
            appName = "应用乙",
            backupMode = BackupMode.ROOT,
            archivePath = archiveFile2.absolutePath,
            createdAtEpochMs = 2000L,
            encrypted = true,
            userId = 999,
            userLabel = "分身 #999",
            isSystemApp = true,
            includesPrivateData = true,
            preservesLoginMeta = true,
            sessionId = "batch_2000",
            sessionLabel = "2026-12-09 17:15 备份",
            iconPixelGrid = List(16) { idx -> (0xFF000000.toInt() or (idx * 0x111111)) },
            isIncremental = true,
            parentArchiveId = "u0_pkg.a_100",
            indexPath = "/tmp/pkg.b.index.json",
            skippedFilesCount = 42
        )

        store.upsertRecord(rec1)
        store.upsertRecord(rec2)

        val loaded = store.loadRecords(pruneMissing = true)
        assertEquals(2, loaded.size)
        assertEquals("u999_pkg.b_200", loaded[0].id)
        assertEquals(999, loaded[0].userId)
        assertEquals("分身 #999", loaded[0].userLabel)
        assertTrue(loaded[0].isSystemApp)
        assertTrue(loaded[0].includesPrivateData)
        assertTrue(loaded[0].preservesLoginMeta)
        assertEquals("batch_2000", loaded[0].sessionId)
        assertEquals("2026-12-09 17:15 备份", loaded[0].sessionLabel)
        assertEquals(16, loaded[0].iconPixelGrid.size)
        assertEquals(0xFF000000.toInt(), loaded[0].iconPixelGrid.first())
        assertTrue(loaded[0].isIncremental)
        assertEquals("u0_pkg.a_100", loaded[0].parentArchiveId)
        assertEquals("/tmp/pkg.b.index.json", loaded[0].indexPath)
        assertEquals(42, loaded[0].skippedFilesCount)
        // 验证旧格式无 sessionId/iconPixelGrid/增量字段时向后兼容默认值
        assertEquals("", loaded[1].sessionId)
        assertTrue(loaded[1].iconPixelGrid.isEmpty())
        assertEquals(false, loaded[1].isIncremental)
        assertNull(loaded[1].parentArchiveId)

        // 更新校验状态、备注与锁定防误删状态，并确认落盘文件包含 UTF-8 中文文本
        store.updateVerifyState("u0_pkg.a_100", VerifyState.VALID)
        store.updateNote("u0_pkg.a_100", "刷机前留档")
        store.toggleLock("u0_pkg.a_100")
        val afterVerify = store.loadRecords(pruneMissing = true)
        val recA = afterVerify.first { it.id == "u0_pkg.a_100" }
        assertEquals(VerifyState.VALID, recA.verifiedState)
        assertEquals("刷机前留档", recA.note)
        assertTrue(recA.isLocked)
        assertTrue(indexFile.readText(Charsets.UTF_8).contains("分身 #999"))
        assertTrue(indexFile.readText(Charsets.UTF_8).contains("刷机前留档"))

        // 删除磁盘文件后，pruneMissing = true 应自动过滤该失效条目
        assertTrue(archiveFile2.delete())
        val pruned = store.loadRecords(pruneMissing = true)
        assertEquals(1, pruned.size)
        assertEquals("u0_pkg.a_100", pruned.first().id)

        // 删除索引条目
        val remaining = store.removeRecord("u0_pkg.a_100")
        assertTrue(remaining.isEmpty())
    }

    /**
     * 验证扩展数据归档（`isExtendedData = true`、`extendedDataType = CONTACTS`）的持久化往返，
     * 以及与应用归档共享同一 `sessionId` 聚合进同一 [io.cratebackup.app.domain.BackupSession] 的行为。
     */
    @Test
    fun catalogStore_extendedDataRecord_persistsAndGroupsIntoSameSession() = runTest {
        val indexFile = File(tempFolder.root, "catalog_ext.json")
        val appFile = tempFolder.newFile("app_shared.cbak")
        val extFile = tempFolder.newFile("ext_contacts.cbak")
        val store = ArchiveCatalogStore(indexFile)

        val sharedSessionId = "batch_unified_1000"
        val sharedLabel = "2026-12-09 19:30 备份"
        val appRec = ArchiveRecord(
            id = "u0_pkg.demo_1000",
            packageName = "pkg.demo",
            appName = "演示应用",
            versionName = "1.0",
            backupMode = BackupMode.ROOT,
            archivePath = appFile.absolutePath,
            archiveSizeBytes = 4096L,
            blake3Hash = "h_app",
            encrypted = false,
            createdAtEpochMs = 1000L,
            compressionLevel = CompressionLevel.BALANCED,
            sessionId = sharedSessionId,
            sessionLabel = sharedLabel
        )
        val extRec = ArchiveRecord(
            id = "ext_contacts_1001",
            packageName = "ext.contacts",
            appName = "联系人",
            versionName = "扩展数据",
            backupMode = BackupMode.ROOT,
            archivePath = extFile.absolutePath,
            archiveSizeBytes = 1024L,
            blake3Hash = "h_ext",
            encrypted = false,
            createdAtEpochMs = 1001L,
            compressionLevel = CompressionLevel.BALANCED,
            sessionId = sharedSessionId,
            sessionLabel = sharedLabel,
            includesApk = false,
            isExtendedData = true,
            extendedDataType = ExtendedDataType.CONTACTS
        )

        store.upsertRecord(appRec)
        store.upsertRecord(extRec)

        val loaded = store.loadRecords(pruneMissing = true)
        assertEquals(2, loaded.size)
        val loadedExt = loaded.first { it.id == "ext_contacts_1001" }
        assertTrue(loadedExt.isExtendedData)
        assertEquals(ExtendedDataType.CONTACTS, loadedExt.extendedDataType)

        val sessions = CrateBackupViewModel.groupArchivesIntoSessions(loaded)
        assertEquals(1, sessions.size)
        assertEquals(sharedSessionId, sessions.first().sessionId)
        assertEquals(2, sessions.first().archives.size)
        assertEquals(5120L, sessions.first().totalSizeBytes)
    }

    /**
     * 验证索引 JSON 损坏时会先隔离备份至 `.corrupt-*` 文件保留现场，后续写入新记录不会静默抹除损坏原件。
     *
     * 回归风险：防止读取异常静默返回空列表后被下一次 `upsertRecord` 彻底覆盖丢失全部历史索引。
     */
    @Test
    fun catalogStore_corruptJson_quarantinesFileInsteadOfSilentlyOverwriting() = runTest {
        val indexFile = File(tempFolder.root, "catalog_corrupt.json")
        val corruptPayload = "{not-valid-json-truncated"
        indexFile.writeText(corruptPayload, Charsets.UTF_8)
        val archiveFile = tempFolder.newFile("fresh_app.cbak")
        val store = ArchiveCatalogStore(indexFile)

        val newRecord = ArchiveRecord(
            id = "u0_pkg.fresh_3000",
            packageName = "pkg.fresh",
            appName = "新归档",
            versionName = "1.0",
            backupMode = BackupMode.NON_ROOT,
            archivePath = archiveFile.absolutePath,
            archiveSizeBytes = 512L,
            blake3Hash = "fresh-hash",
            encrypted = false,
            createdAtEpochMs = 3000L,
            compressionLevel = CompressionLevel.BALANCED
        )

        val updated = store.upsertRecord(newRecord)
        assertEquals(1, updated.size)
        assertEquals(newRecord.id, updated.single().id)

        val quarantinedFiles = tempFolder.root.listFiles().orEmpty()
            .filter { it.name.startsWith("catalog_corrupt.json.corrupt-") }
        assertEquals("损坏索引必须被隔离保留且不与新索引混淆", 1, quarantinedFiles.size)
        assertEquals(corruptPayload, quarantinedFiles.single().readText(Charsets.UTF_8))

        val reloaded = store.loadRecords(pruneMissing = true)
        assertEquals(1, reloaded.size)
        assertEquals(newRecord.id, reloaded.single().id)
    }
}
