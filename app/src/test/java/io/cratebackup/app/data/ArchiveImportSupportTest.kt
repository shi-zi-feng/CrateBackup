package io.cratebackup.app.data

import io.cratebackup.app.domain.ArchiveManifest
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.domain.isMediaArchive
import io.cratebackup.app.nativebridge.NativeVerifyArchiveResult
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 验证接收归档转为恢复目录记录的元数据、口令降级与索引登记行为。 */
class ArchiveImportSupportTest {

    /** 提供相互隔离的临时归档和目录索引，避免测试触碰用户备份文件。 */
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /** 确认已验证归档优先采用清单字段并恢复可移植批次，防止跨设备后同批备份散落成单项。 */
    @Test
    fun createRecordFromVerifiedArchive_usesManifestMetadata() {
        val file = temporaryFolder.newFile("demo.cbak").apply { writeBytes(ByteArray(32)) }
        val manifest = ArchiveManifest(
            packageName = "com.example.demo",
            appName = "演示应用",
            versionName = "2.4.1",
            versionCode = 20401,
            backupMode = BackupMode.ROOT,
            compressionLevel = CompressionLevel.ULTRA,
            encrypted = false,
            createdAtEpochMs = 1_765_000_000_000L,
            apkEntryNames = listOf("base.apk"),
            includesPrivateData = true,
            userId = 999,
            userLabel = "分身 #999",
            preservesLoginMeta = true,
            sessionId = "batch_cross_device_1765000000000",
            sessionLabel = "2026-12-06 10:00 备份"
        )

        val record = ArchiveImportSupport.createRecord(
            file,
            NativeVerifyArchiveResult(
                ok = true,
                valid = true,
                actualBlake3 = "verified-hash",
                manifestJson = manifest.toJsonString(),
                encrypted = false
            )
        )!!

        assertEquals("com.example.demo", record.packageName)
        assertEquals("演示应用", record.appName)
        assertEquals("2.4.1", record.versionName)
        assertEquals(999, record.userId)
        assertEquals("分身 #999", record.userLabel)
        assertEquals(VerifyState.VALID, record.verifiedState)
        assertEquals("verified-hash", record.blake3Hash)
        assertTrue(record.includesPrivateData)
        assertTrue(record.preservesLoginMeta)
        assertEquals("batch_cross_device_1765000000000", record.sessionId)
        assertEquals("2026-12-06 10:00 备份", record.sessionLabel)
    }

    /**
     * 验证导入的照片与视频扩展归档恢复类型标记，防止跨设备后媒体范围被误判为空。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun createRecordFromVerifiedExtendedMediaArchive_restoresMediaType() {
        listOf(ExtendedDataType.PHOTOS, ExtendedDataType.VIDEOS).forEach { type ->
            val file = temporaryFolder.newFile(
                "ext.${type.name.lowercase()}_vext_20261218_005033.cbak"
            ).apply { writeBytes(ByteArray(32)) }
            val manifest = ArchiveManifest(
                packageName = "ext.${type.name.lowercase()}",
                appName = type.label,
                versionName = "扩展数据",
                versionCode = 1L,
                backupMode = BackupMode.ROOT,
                compressionLevel = CompressionLevel.BALANCED,
                encrypted = false,
                createdAtEpochMs = 1_797_526_233_106L,
                apkEntryNames = emptyList(),
                includesPrivateData = true,
                userLabel = "扩展数据",
                includesApk = false
            )

            val record = ArchiveImportSupport.createRecord(
                file,
                NativeVerifyArchiveResult(
                    ok = true,
                    valid = true,
                    actualBlake3 = "verified-hash",
                    manifestJson = manifest.toJsonString(),
                    encrypted = false
                )
            )!!

            assertTrue(record.isExtendedData)
            assertEquals(type, record.extendedDataType)
            assertTrue(!record.includesApk)
            assertTrue(record.isMediaArchive())
        }
    }

    /**
     * 验证旧索引中的扩展照片归档可按保留元信息补回类型，防止已导入备份仍显示为普通应用。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun parseLegacyCatalogRecord_infersExtendedMediaType() {
        val rawCatalog = """
            [{
              "id":"import_photo",
              "packageName":"ext.photos",
              "appName":"相册照片",
              "versionName":"扩展数据",
              "backupMode":"ROOT",
              "archivePath":"/tmp/ext.photos.cbak",
              "archiveSizeBytes":32,
              "blake3Hash":"hash",
              "encrypted":false,
              "createdAtEpochMs":1797526233106,
              "compressionLevel":"BALANCED",
              "userLabel":"扩展数据",
              "includesApk":false,
              "isExtendedData":false
            }]
        """.trimIndent()

        val record = ArchiveCatalogStore.parseRecordsJson(rawCatalog).single()

        assertTrue(record.isExtendedData)
        assertEquals(ExtendedDataType.PHOTOS, record.extendedDataType)
        assertTrue(record.isMediaArchive())
    }

    /** 确认缺少正确口令时仍登记加密归档且保持未验证，避免接收文件从恢复入口消失。 */
    @Test
    fun createRecordWhenEncryptedArchiveNeedsPassword_usesFilenameAndRemainsUnverified() {
        val file = temporaryFolder.newFile(
            "u999_com.example.demo_v2.4.1_20261210_123456.cbak"
        ).apply { writeBytes(ByteArray(16)) }

        val record = ArchiveImportSupport.createRecord(
            file,
            NativeVerifyArchiveResult(
                ok = false,
                valid = false,
                error = "Authentication failed: passphrase required"
            )
        )!!

        assertEquals("com.example.demo", record.packageName)
        assertEquals("2.4.1", record.versionName)
        assertEquals(999, record.userId)
        assertTrue(record.encrypted)
        assertEquals(VerifyState.UNKNOWN, record.verifiedState)
        assertTrue(record.sessionId.startsWith("import_"))
    }

    /** 确认普通文件不会混入归档目录。 */
    @Test
    fun createRecord_rejectsNonArchiveFiles() {
        val file = temporaryFolder.newFile("notes.txt")
        assertEquals(null, ArchiveImportSupport.createRecord(file, NativeVerifyArchiveResult(ok = true, valid = true)))
    }

    /** 确认收到的有效归档恢复清单批次信息并写入可查询的恢复目录记录。 */
    @Test
    fun importArchiveFile_registersReceivedArchiveInRestoreCatalog() = kotlinx.coroutines.test.runTest {
        val directory = temporaryFolder.newFolder("received")
        val archive = File(directory, "u999_com.example.demo_v2.4.1_20261210_123456.cbak")
            .apply { writeBytes(ByteArray(16)) }
        val store = ArchiveCatalogStore(File(temporaryFolder.root, "catalog.json"))
        val repo = BackupPipelineRepository(
            workCacheDir = temporaryFolder.newFolder("work"),
            nativeEngine = FakeImportNativeEngine(),
            rootShellHelper = io.cratebackup.app.data.RootShellHelper(),
            catalogStore = store
        )

        val imported = repo.importArchiveFile(archive)
        val catalog = store.loadRecords(pruneMissing = true)

        assertEquals("com.example.demo", imported?.packageName)
        assertEquals("batch_import_fixture", imported?.sessionId)
        assertEquals(1, catalog.size)
        assertEquals(imported?.id, catalog.single().id)
    }

    /** 确认分别导入的归档只要携带同一可移植批次 ID，就仍保留在同一恢复批次中。 */
    @Test
    fun importArchiveFiles_withSharedPortableSession_keepsBatchGrouping() = kotlinx.coroutines.test.runTest {
        val directory = temporaryFolder.newFolder("received_batch")
        val firstArchive = File(directory, "first.cbak").apply { writeBytes(ByteArray(16)) }
        val secondArchive = File(directory, "second.cbak").apply { writeBytes(ByteArray(24)) }
        val store = ArchiveCatalogStore(File(temporaryFolder.root, "batch_catalog.json"))
        val repo = BackupPipelineRepository(
            workCacheDir = temporaryFolder.newFolder("batch_work"),
            nativeEngine = FakeImportNativeEngine(),
            rootShellHelper = io.cratebackup.app.data.RootShellHelper(),
            catalogStore = store
        )

        assertTrue(repo.importArchiveFile(firstArchive) != null)
        assertTrue(repo.importArchiveFile(secondArchive) != null)
        val importedRecords = store.loadRecords(pruneMissing = true)

        assertEquals(2, importedRecords.size)
        assertTrue(importedRecords.all { it.sessionId == "batch_import_fixture" })
        assertTrue(importedRecords.all { it.sessionLabel == "跨设备导入批次" })
    }

    /** 为目录导入测试提供确定性的归档校验结果，避免依赖 JNI 文件内容。 */
    private class FakeImportNativeEngine : io.cratebackup.app.nativebridge.BackupNativeEngine by
        io.cratebackup.app.nativebridge.DefaultRustNativeEngine() {
        /** 返回固定的有效清单，隔离导入目录逻辑与原生解码实现。 */
        override fun verifyArchive(
            archivePath: String,
            expectedBlake3: String?,
            passphrase: String?
        ): NativeVerifyArchiveResult = NativeVerifyArchiveResult(
            ok = true,
            valid = true,
            actualBlake3 = "fake-import-hash",
            manifestJson = ArchiveManifest(
                packageName = "com.example.demo",
                appName = "演示应用",
                versionName = "2.4.1",
                versionCode = 20401,
                backupMode = BackupMode.NON_ROOT,
                compressionLevel = CompressionLevel.BALANCED,
                encrypted = false,
                createdAtEpochMs = 1_765_000_000_000L,
                apkEntryNames = listOf("base.apk"),
                includesPrivateData = false,
                sessionId = "batch_import_fixture",
                sessionLabel = "跨设备导入批次"
            ).toJsonString()
        )
    }
}
