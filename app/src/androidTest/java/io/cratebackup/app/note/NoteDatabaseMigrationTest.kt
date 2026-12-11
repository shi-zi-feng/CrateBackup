package io.cratebackup.app.note

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.cratebackup.app.data.ArchiveCatalogStore
import io.cratebackup.app.data.BackupPipelineRepository
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.domain.ArchiveManifest
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.nativebridge.BackupProgressCallback
import io.cratebackup.app.nativebridge.DefaultRustNativeEngine
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 在 Android SQLite 中验证真实写表事务、回收站和图片关联的迁移行为。 */
@RunWith(AndroidJUnit4::class)
class NoteDatabaseMigrationTest {
    /**
     * 手动测试实际归档解包及 Root 发布，防止仅凭合成表测试漏掉原厂约束、发布与重复恢复的回归。
     * 仅在显式指定 `smoke_source` 时运行，要求目标设备已授权 Root 且安装对应的原厂笔记。
     * 测试创建带标记的普通和回收站笔记，保留两条记录供原厂应用复核，最后删除私有归档副本。
     */
    @Test
    fun restoresSyntheticArchiveThroughPipeline() = runBlocking {
        val sourceName = InstrumentationRegistry.getArguments().getString("smoke_source")
        assumeTrue(!sourceName.isNullOrEmpty())
        val source = NoteVendor.valueOf(requireNotNull(sourceName))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val work = File(context.cacheDir, "note-smoke-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val image = File(work, "test.png")
            Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888).useBitmap { bitmap ->
                bitmap.eraseColor(0xff4255ff.toInt())
                image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            }
            val data = File(work, "fixture").apply { mkdir() }
            val database = initialize(data, source)
            val now = System.currentTimeMillis()
            val active = PortableNote(NoteVendor.entries.first { it != source }, "active", "smoke",
                "CrateBackup 迁移测试", now - 1000, now, "CrateBackup 图片测试", "公开合成正文",
                now - 2000, now - 1000, 0, 0, listOf(NotePhoto("test", image, "image/png", 32, 24)))
            convert(data, database, source, NoteReadResult(listOf(active, active.copy(
                key = "trash", title = "CrateBackup 回收站测试", removed = now, photos = emptyList()
            )), 0, 0))
            val engine = DefaultRustNativeEngine()
            val root = RootShellHelper()
            assertTrue("CrateBackup 尚未取得 Root", root.execSu("id -u").stdout.trim() == "0")
            val repo = BackupPipelineRepository(File(work, "restore"), engine, root,
                ArchiveCatalogStore(File(work, "index.json")))
            val archive = File(work, "smoke.cbak")
            val manifest = ArchiveManifest(packageName = source.packageName, appName = source.label,
                versionName = source.versionName, versionCode = 1, backupMode = BackupMode.ROOT,
                compressionLevel = CompressionLevel.BALANCED, encrypted = false, createdAtEpochMs = now,
                apkEntryNames = emptyList(), includesPrivateData = true, includesApk = false)
            val roots = listOf("data_ce", "external_data").filter { File(data, it).isDirectory }
            val packed = engine.createBackup(manifest.toJsonString(), roots.map { File(data, it).path },
                roots, archive.path, 3, null, File(work, "cancel").path, object : BackupProgressCallback {
                    /**
                     * 忽略同步打包的进度通知，测试通过归档和恢复结果判断成功。
                     * @param chunkIndex 当前分片。
                     * @param totalChunks 总分片数。
                     * @param bytesProcessed 已处理字节数。
                     * @param totalBytes 总字节数。
                     * @param speedBytesPerSec 当前吞吐速度。
                     */
                    override fun onProgress(chunkIndex: Int, totalChunks: Int, bytesProcessed: Long,
                        totalBytes: Long, speedBytesPerSec: Long) = Unit
                })
            assertTrue("无法打包合成归档", packed.ok)
            val record = requireNotNull(repo.importArchiveFile(archive))
            val first = repo.restoreArchive(record, BackupMode.ROOT, null) { _, _ -> }
            assertTrue(first.message, first.success && first.message.contains("新增普通笔记 1 条，回收站 1 条，图片 1 张"))
            val second = repo.restoreArchive(record, BackupMode.ROOT, null) { _, _ -> }
            assertTrue(second.message, second.success &&
                second.message.contains("新增普通笔记 0 条，回收站 0 条，图片 0 张") && second.message.contains("已存在 2 条"))
        } finally {
            work.deleteRecursively()
        }
    }

    /**
     * 测试六个方向，每个方向都验证公开文本和图片、删除时间、锁定过滤和重复恢复。
     * 使用应用缓存中的合成数据，结束时回收临时文件，不接触任何原厂应用。
     */
    @Test
    fun migratesAndReadsBackAllSixDirections() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val work = File(context.cacheDir, "note-test-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val image = File(work, "test.png")
            Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888).useBitmap { bitmap ->
                image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            }
            val photo = NotePhoto("fixture-photo", image, "image/png", 16, 12)
            for (source in NoteVendor.entries) {
                val sourceRoot = File(work, "source-${source.name}").apply { mkdir() }
                val input = initialize(sourceRoot, source)
                val base = PortableNote(
                    NoteVendor.entries.first { it != source }, "normal", "f", "目录", 100L, 200L,
                    "公开标题", "第一行 <&>\n第二行", 1_790_000_000_000L, 1_790_000_001_000L, 0, 0, listOf(photo)
                )
                val sourceNotes = listOf(base, base.copy(key = "trash", title = "已删除", body = "回收站正文",
                    photos = emptyList(), removed = base.updated + 1_000), base.copy(key = "locked", title = "锁定样本", photos = emptyList()))
                convert(sourceRoot, input, source, NoteReadResult(sourceNotes, 0, 0))
                SQLiteDatabase.openDatabase(input.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                    val protect = when (source) {
                        NoteVendor.XIAOMI -> "UPDATE note SET parent_id=-4 WHERE title=?"
                        NoteVendor.OPPO -> "UPDATE rich_notes SET encrypted=1 WHERE title=?"
                        NoteVendor.VIVO -> "UPDATE notestable SET isEncrypted=1 WHERE note_title=?"
                    }
                    db.execSQL(protect, arrayOf("锁定样本"))
                }
                val portable = NoteArchiveReader.read(sourceRoot, input, source) {}
                assertEquals(1, portable.locked)
                assertEquals(0, portable.unsupported)
                assertEquals(2, portable.notes.size)
                for (target in NoteVendor.entries.filter { it != source }) {
                    val targetRoot = File(work, "${source.name}-${target.name}").apply { mkdir() }
                    val targetDb = initialize(targetRoot, target)
                    val first = convert(targetRoot, targetDb, target, portable)
                    assertEquals(1, first.active)
                    assertEquals(1, first.trash)
                    assertEquals(1, first.photos)
                    val after = NoteArchiveReader.read(targetRoot, targetDb, target) {}
                    val trash = after.notes.single { it.removed > 0 }
                    val active = after.notes.single { it.removed == 0L }
                    assertEquals(base.body, active.body)
                    assertEquals(base.title, active.title)
                    assertEquals(base.created, active.created)
                    assertEquals(base.updated, active.updated)
                    assertEquals(sourceNotes[1].removed, trash.removed)
                    assertEquals(sourceNotes[1].updated, trash.updated)
                    assertTrue(active.folderName.contains("目录"))
                    assertEquals(image.noteDigest("SHA-256"), active.photos.single().file.noteDigest("SHA-256"))
                    val second = convert(targetRoot, targetDb, target, portable)
                    assertEquals(0, second.active + second.trash)
                    assertEquals(2, second.existing)
                }
            }
        } finally {
            work.deleteRecursively()
        }
    }

    /**
     * 使用包含厂商字段约束的空库初始化测试目录。
     * @param root 测试归档根目录。
     * @param vendor 测试目标厂商。
     * @return 已关闭的 SQLite 文件。
     */
    private fun initialize(root: File, vendor: NoteVendor): File {
        val file = File(root, "data_ce/databases/${vendor.databaseName}")
        check(file.parentFile!!.mkdirs())
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            for (sql in schema(vendor)) db.execSQL(sql)
            db.version = vendor.schemaVersion
        }
        return file
    }

    /**
     * 运行生产转换器并把暂存图片放到测试归档中的对应目录。
     * @param root 测试归档根目录。
     * @param db 已初始化的原厂空库或上次生成的测试库。
     * @param vendor 目标厂商。
     * @param source 已过滤的笔记。
     * @return 转换统计。
     */
    private fun convert(root: File, db: File, vendor: NoteVendor, source: NoteReadResult): NoteWriteResult {
        val stage = File(root, "preview").apply { mkdir() }
        val written = NoteDatabaseWriter.append(db, vendor, source, stage) {}
        val prefix = when (vendor) {
            NoteVendor.XIAOMI -> "data_ce/files/attachment"
            NoteVendor.OPPO -> "data_ce/files"
            NoteVendor.VIVO -> "external_data/files/Pictures/.vivoNotes"
        }
        for ((src, path) in written.files) {
            val file = File(root, "$prefix/$path")
            file.parentFile!!.mkdirs()
            src.copyTo(file)
        }
        return written
    }

    /**
     * 返回适配器使用的关键原厂字段。保留主键、默认值与附件外键以验证真实 SQLite 行为。
     * @param vendor 目标厂商。
     * @return 按依赖顺序执行的建表语句。
     */
    private fun schema(vendor: NoteVendor): List<String> = when (vendor) {
        NoteVendor.XIAOMI -> listOf(
            """CREATE TABLE note (_id INTEGER PRIMARY KEY AUTOINCREMENT, type INTEGER, parent_id INTEGER,
                origin_parent_id INTEGER DEFAULT 0, title TEXT, subject TEXT, plain_text TEXT, snippet TEXT,
                created_date INTEGER, modified_date INTEGER, moved_date INTEGER, stick_date INTEGER,
                alert_date INTEGER DEFAULT 0, deletion_tag INTEGER DEFAULT 0, note_content_type TEXT DEFAULT 'common')""",
            """CREATE TABLE data (_id INTEGER PRIMARY KEY AUTOINCREMENT, note_id INTEGER, mime_type TEXT, content TEXT,
                created_date INTEGER, modified_date INTEGER, file_id TEXT)"""
        )
        NoteVendor.OPPO -> listOf(
            "CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)",
            "INSERT INTO room_master_table VALUES(42,'3c6bbe8453f320e1a83e42092079816b')",
            """CREATE TABLE folders (guid TEXT PRIMARY KEY, name TEXT, created_time INTEGER, modify_time INTEGER,
                state INTEGER, encrypted INTEGER DEFAULT 0, encrypted_pre INTEGER DEFAULT 0, encryptSysVersion INTEGER)""",
            """CREATE TABLE rich_notes (local_id TEXT PRIMARY KEY, text TEXT, raw_text TEXT, html_text TEXT,
                folder_id TEXT, timestamp INTEGER, create_time INTEGER, update_time INTEGER, top_time INTEGER,
                recycle_time INTEGER, title TEXT, raw_title TEXT, skin_id TEXT, alarm_time INTEGER, state INTEGER,
                deleted INTEGER, version INTEGER, is_preset INTEGER DEFAULT 0, encrypted INTEGER DEFAULT 0,
                encrypted_pre INTEGER DEFAULT 0, encryptSysVersion INTEGER)""",
            """CREATE TABLE attachments (attachment_id TEXT PRIMARY KEY, rich_note_id TEXT REFERENCES rich_notes(local_id),
                type INTEGER, state INTEGER, md5 TEXT, width INTEGER, height INTEGER, file_name TEXT)"""
        )
        NoteVendor.VIVO -> listOf(
            """CREATE TABLE notestable (_id INTEGER PRIMARY KEY, date, content TEXT, color INTEGER,
                has_passwd INTEGER DEFAULT 0, curtimemillis INTEGER, createtime INTEGER, content_no_tag TEXT,
                folderID INTEGER, reachable_encrypted_content TEXT, new_content TEXT, font_style_position TEXT,
                is_stick_top INTEGER, time_for_top_sort INTEGER, note_title TEXT, picture_ext_info TEXT, has_photo INTEGER,
                paper_margin BLOB, guid TEXT, note_book_guid TEXT, come_type INTEGER, xhtml_content TEXT,
                style_configs TEXT, content_digest TEXT, attr_update_time INTEGER, content_update_time INTEGER, auid TEXT,
                state INTEGER DEFAULT 0, is_default INTEGER DEFAULT 0, isEncrypted INTEGER DEFAULT 0, move_private INTEGER DEFAULT 0,
                has_alarm INTEGER DEFAULT 0, has_contact INTEGER DEFAULT 0, special_state INTEGER DEFAULT 0)""",
            """CREATE TABLE notes_folder (_id INTEGER PRIMARY KEY, guid TEXT, auid TEXT, folder_name TEXT,
                new_folder_name TEXT, create_time INTEGER, update_time INTEGER, item_order INTEGER, fold_status INTEGER DEFAULT 1)""",
            """CREATE TABLE notes_picture (_id INTEGER PRIMARY KEY, noteid INTEGER, picture TEXT, guid TEXT,
                mime TEXT, note_guid TEXT, create_time INTEGER, update_time INTEGER, scoped_storage INTEGER,
                sort INTEGER, auid TEXT, resource_type INTEGER)""",
            "CREATE TABLE notes_record (noteid INTEGER)",
            "CREATE TABLE resources (note_id INTEGER)"
        )
    }

    /**
     * 使用单个合成位图；结束时即使测试失败也回收像素内存。
     * @param block 位图操作。
     */
    private fun Bitmap.useBitmap(block: (Bitmap) -> Unit) {
        try {
            block(this)
        } finally {
            recycle()
        }
    }
}
