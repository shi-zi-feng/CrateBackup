package io.cratebackup.app.data

import io.cratebackup.app.domain.ArchiveManifest
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSettings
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

    /**
     * 验证 `isSafCachePath` 能准确识别 POSIX 与 Windows 分隔符下的 SAF 私有缓存路径，且不误判普通备份目录。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun isSafCachePath_distinguishesSafCacheFromPrimaryDirectories() {
        assertTrue(
            ArchiveImportSupport.isSafCachePath(
                "/data/user/0/io.cratebackup.app/files/saf_archive_cache/abc123/demo.cbak"
            )
        )
        assertTrue(
            ArchiveImportSupport.isSafCachePath(
                "C:\\app\\files\\saf_archive_cache\\abc123\\demo.cbak"
            )
        )
        assertTrue(
            !ArchiveImportSupport.isSafCachePath(
                "/storage/emulated/0/Android/data/io.cratebackup.app/files/CrateBackups/demo.cbak"
            )
        )
    }

    /**
     * 验证 `matchesExistingRecord` 仅在本地主记录已覆盖相同文件名与正数体积时跳过 SAF 重复复制，
     * 避免遗漏不同大小或尚无本地主记录的归档。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun matchesExistingRecord_skipsOnlyWhenNonSafPrimaryMatchesNameAndSize() {
        val localRecord = io.cratebackup.app.domain.ArchiveRecord(
            id = "u0_com.example.demo_1",
            packageName = "com.example.demo",
            appName = "演示应用",
            versionName = "1.0",
            backupMode = BackupMode.NON_ROOT,
            archivePath = "/sdcard/CrateBackups/demo.cbak",
            archiveSizeBytes = 1024L,
            blake3Hash = "hash-1",
            encrypted = false,
            createdAtEpochMs = 1_765_000_000_000L,
            compressionLevel = CompressionLevel.BALANCED,
            verifiedState = VerifyState.VALID
        )
        val safOnlyRecord = localRecord.copy(
            id = "import_saf_only",
            archivePath = "/data/user/0/io.cratebackup.app/files/saf_archive_cache/tree1/saf_only.cbak",
            archiveSizeBytes = 2048L
        )
        val existing = listOf(localRecord, safOnlyRecord)

        assertTrue(ArchiveImportSupport.matchesExistingRecord("demo.cbak", 1024L, existing))
        assertTrue(!ArchiveImportSupport.matchesExistingRecord("demo.cbak", 2048L, existing))
        assertTrue(!ArchiveImportSupport.matchesExistingRecord("saf_only.cbak", 2048L, existing))
        assertTrue(!ArchiveImportSupport.matchesExistingRecord("demo.cbak", 0L, existing))
    }

    /**
     * 验证逻辑去重会将本地完好主记录与损坏的 SAF 镜像缓存副本合并为单一记录，
     * 并保留原有备注与锁定状态，防止查看备份时出现双份且其一校验异常。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun deduplicateRecords_keepsValidPrimaryAndMergesMetadata() = kotlinx.coroutines.test.runTest {
        val primary = io.cratebackup.app.domain.ArchiveRecord(
            id = "u0_com.example.demo_1",
            packageName = "com.example.demo",
            appName = "演示应用",
            versionName = "2.4.1",
            backupMode = BackupMode.SHIZUKU,
            archivePath = "/sdcard/CrateBackups/com.example.demo_v2.4.1_20261223_120000.cbak",
            archiveSizeBytes = 4096L,
            blake3Hash = "same-blake3",
            encrypted = false,
            createdAtEpochMs = 1_765_000_000_000L,
            compressionLevel = CompressionLevel.BALANCED,
            verifiedState = VerifyState.VALID,
            note = "",
            isLocked = false
        )
        val corruptedSafDuplicate = primary.copy(
            id = "import_duplicate_uuid",
            archivePath = "/data/user/0/io.cratebackup.app/files/saf_archive_cache/deadbeef/com.example.demo_v2.4.1_20261223_120000.cbak",
            verifiedState = VerifyState.CORRUPTED,
            note = "重要备份",
            isLocked = true
        )
        val otherApp = primary.copy(
            id = "u0_com.example.other_2",
            packageName = "com.example.other",
            appName = "另一个应用",
            archivePath = "/sdcard/CrateBackups/com.example.other_v1.0_20261223_120500.cbak",
            archiveSizeBytes = 8192L,
            blake3Hash = "other-blake3",
            createdAtEpochMs = 1_765_000_300_000L
        )
        val store = ArchiveCatalogStore(File(temporaryFolder.root, "dedup_catalog.json"))
        store.upsertRecord(corruptedSafDuplicate)
        store.upsertRecord(primary)
        store.upsertRecord(otherApp)

        val deduped = store.deduplicateRecords()
        assertEquals(2, deduped.size)
        val keptDemo = deduped.first { it.packageName == "com.example.demo" }
        assertEquals(primary.id, keptDemo.id)
        assertEquals(VerifyState.VALID, keptDemo.verifiedState)
        assertEquals("重要备份", keptDemo.note)
        assertTrue(keptDemo.isLocked)

        val reloaded = store.loadRecords(pruneMissing = false)
        assertEquals(2, reloaded.size)
    }

    /**
     * 验证恢复默认备份目录时的清理语义：仅移除索引中指向 SAF 缓存的过期记录，
     * 保留全部本地主备份记录不被误删。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun removeRecords_removesOnlyStaleSafCacheEntriesAndKeepsLocalRecords() = kotlinx.coroutines.test.runTest {
        val local = io.cratebackup.app.domain.ArchiveRecord(
            id = "u0_com.example.local_1",
            packageName = "com.example.local",
            appName = "本地应用",
            versionName = "1.0",
            backupMode = BackupMode.NON_ROOT,
            archivePath = "/sdcard/CrateBackups/local.cbak",
            archiveSizeBytes = 1024L,
            blake3Hash = "local-hash",
            encrypted = false,
            createdAtEpochMs = 1_765_000_000_000L,
            compressionLevel = CompressionLevel.BALANCED,
            verifiedState = VerifyState.VALID
        )
        val safCached = local.copy(
            id = "import_saf_cached",
            packageName = "com.example.safonly",
            appName = "SAF 缓存应用",
            archivePath = "/data/user/0/io.cratebackup.app/files/saf_archive_cache/abc/saf.cbak",
            blake3Hash = "saf-hash"
        )
        val store = ArchiveCatalogStore(File(temporaryFolder.root, "reset_catalog.json"))
        store.upsertRecord(local)
        store.upsertRecord(safCached)

        val staleIds = store.loadRecords(pruneMissing = false)
            .filter { ArchiveImportSupport.isSafCachePath(it.archivePath) }
            .mapTo(HashSet()) { it.id }
        val remaining = store.removeRecords(staleIds)

        assertEquals(1, remaining.size)
        assertEquals(local.id, remaining.single().id)
    }

    /**
     * 验证 `importArchiveFile` 遇到 SAF 缓存镜像重复时不写入双份记录，
     * 且当本地主归档后到时会自动取代对应的 SAF 缓存记录。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun importArchiveFile_prefersLocalPrimaryOverSafCacheMirror() = kotlinx.coroutines.test.runTest {
        val localDir = temporaryFolder.newFolder("local_primary")
        val safCacheDir = File(temporaryFolder.newFolder("app_files"), "saf_archive_cache/tree_hash").apply {
            mkdirs()
        }
        val fileName = "com.example.demo_v2.4.1_20261223_120000.cbak"
        val localArchive = File(localDir, fileName).apply { writeBytes(ByteArray(64)) }
        val safArchive = File(safCacheDir, fileName).apply { writeBytes(ByteArray(64)) }
        val store = ArchiveCatalogStore(File(temporaryFolder.root, "saf_dedup_catalog.json"))
        val repo = BackupPipelineRepository(
            workCacheDir = temporaryFolder.newFolder("saf_dedup_work"),
            nativeEngine = FakeImportNativeEngine(),
            rootShellHelper = io.cratebackup.app.data.RootShellHelper(),
            catalogStore = store
        )

        // 先导入 SAF 缓存副本，再导入本地主归档：应由本地主归档取代 SAF 缓存记录。
        val safRecord = repo.importArchiveFile(safArchive)
        assertTrue(safRecord != null)
        assertEquals(1, store.loadRecords(pruneMissing = false).size)

        val localRecord = repo.importArchiveFile(localArchive)
        assertTrue(localRecord != null)
        val afterLocal = store.loadRecords(pruneMissing = false)
        assertEquals(1, afterLocal.size)
        assertTrue(!ArchiveImportSupport.isSafCachePath(afterLocal.single().archivePath))

        // 再次导入 SAF 缓存副本：应直接复用已有本地主记录，不产生重复条目。
        val repeatedSaf = repo.importArchiveFile(safArchive)
        assertEquals(afterLocal.single().id, repeatedSaf?.id)
        assertEquals(1, store.loadRecords(pruneMissing = false).size)
    }

    /**
     * 验证读权限、文件缺失、口令认证与内容错误独立归类，防止系统拒绝读取时误标损坏或泄露原始错误。
     */
    @Test
    fun verificationSeparatesUnavailableFromDamaged() {
        for ((error, state) in listOf(
            "I/O error: Operation not permitted" to VerifyState.UNKNOWN,
            "Authentication failed: private" to VerifyState.UNKNOWN,
            "Invalid archive: private" to VerifyState.CORRUPTED,
            "BLAKE3 checksum mismatch: private" to VerifyState.CORRUPTED
        )) {
            val outcome = BackupPipelineRepository.verificationOutcome(
                NativeVerifyArchiveResult(false, false, error = error), false
            )
            assertEquals(state, outcome.verifyState)
            assertTrue(!outcome.message.contains("private"))
        }
        assertEquals(VerifyState.UNKNOWN, BackupPipelineRepository.verificationOutcome(null, true).verifyState)
    }

    /**
     * 验证只有当前选定的 Root 目录能启用特权校验，普通归档与去重快照传递各自的校验参数，
     * 缺少授权时保持未确认状态，且每次都回收请求文件，防止口令残留和跨目录提权。
     */
    @Test
    fun verifySelectedRootArchivesWithoutPrivateCopies() = kotlinx.coroutines.test.runTest {
        val work = temporaryFolder.newFolder("verify_work")
        val bin = temporaryFolder.newFolder("bin")
        File(bin, "libcratebackup_cli.so").apply { createNewFile(); setExecutable(true) }
        val store = ArchiveCatalogStore(File(temporaryFolder.root, "verify_catalog.json"))
        val requests = mutableListOf<org.json.JSONObject>()
        val shell = object : RootShellHelper() {
            /**
             * 记录私有请求以核对 ID 和摘要的路由，模拟 Root 校验成功，不启动真实进程。
             * @param cli 测试工具占位文件。
             * @param request UTF-8 参数文件。
             * @param asRoot 是否请求特权。
             * @param onProgress 本测试无需上报进度。
             * @return 固定成功响应。
             */
            override suspend fun runArchiveVerifyCli(
                cli: File, request: File, asRoot: Boolean, onProgress: (Long, Long) -> Unit
            ): String {
                assertTrue(asRoot)
                requests.add(org.json.JSONObject(request.readText(Charsets.UTF_8)))
                return """{"ok":true,"valid":true}"""
            }
        }
        val repo = BackupPipelineRepository(work, FakeImportNativeEngine(), shell, store, nativeLibraryDir = bin)
        val settings = BackupSettings(mode = BackupMode.ROOT, backupDirPath = "/storage/emulated/0/Selected")
        val base = requireNotNull(repo.importArchiveFile(temporaryFolder.newFile("seed.cbak")))
        val record = base.copy(archivePath = "${settings.backupDirPath}/file.cbak")
        assertEquals(VerifyState.VALID, repo.verifyArchive(record, null, settings).verifyState)
        assertEquals(base.blake3Hash, requests.single().getString("expected"))
        assertTrue(!requests.single().getBoolean("cdc"))
        val snapshot = record.copy(
            archivePath = "${settings.backupDirPath}/cdc_vault/snapshots/snap_1.json",
            isCdcSnapshot = true, blake3Hash = "snap_1"
        )
        assertEquals(VerifyState.VALID, repo.verifyArchive(snapshot, "unused", settings).verifyState)
        assertTrue(requests.last().getBoolean("cdc"))
        assertTrue(!requests.last().has("passphrase"))
        assertEquals("snap_1", requests.last().getString("expected"))
        for (other in listOf(settings.copy(mode = BackupMode.NON_ROOT), settings.copy(backupDirPath = "/storage/emulated/0/Other"))) {
            assertEquals(VerifyState.UNKNOWN, repo.verifyArchive(record, null, other).verifyState)
        }
        assertEquals(2, requests.size)
        assertEquals(VerifyState.UNKNOWN, store.loadRecords(false).single().verifiedState)
        assertTrue(work.listFiles().isNullOrEmpty())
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
