package io.cratebackup.app.note

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** 在目标应用数据库副本上追加便签，产出需要与主库一同发布的图片。 */
internal object NoteDatabaseWriter {
    /**
     * 转换并验证目标数据库。事务失败会回滚整批数据库改动，暂存图片由调用方清理。
     * @param file 与目标真机一致的本地 SQLite 快照。
     * @param vendor 已完成目标版本检查的厂商。
     * @param source 公开源笔记及跳过计数。
     * @param staging 生成 vivo 图片预览的私有目录。
     * @param checkActive 调用方的取消检查。
     * @return 新增和跳过统计，以及待发布图片。
     */
    fun append(
        file: File,
        vendor: NoteVendor,
        source: NoteReadResult,
        staging: File,
        checkActive: () -> Unit
    ): NoteWriteResult {
        val files = linkedMapOf<String, File>()
        var active = 0
        var trash = 0
        var photos = 0
        var existing = 0
        var unsupported = source.unsupported
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            NoteArchiveReader.validate(db, vendor)
            db.setForeignKeyConstraintsEnabled(true)
            db.beginTransaction()
            try {
                for (note in source.notes) {
                    checkActive()
                    if (vendor == NoteVendor.VIVO && listOf("__END_OF_CONTENT__", "__END_OF_PART__", "_TAG_OF_")
                            .any { it in note.body }
                    ) {
                        unsupported++
                        continue
                    }
                    val inserted = when (vendor) {
                        NoteVendor.XIAOMI -> xiaomi(db, note, files)
                        NoteVendor.OPPO -> oppo(db, note, files)
                        NoteVendor.VIVO -> vivo(db, note, staging, files)
                    }
                    if (inserted) {
                        if (note.removed == 0L) active++ else trash++
                        photos += note.photos.size
                    } else {
                        existing++
                    }
                }
                if (db.scalarText("PRAGMA foreign_key_check") != null) {
                    throw NoteMigrationException("转换后的笔记附件关联校验失败")
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            db.disableWriteAheadLogging()
            if (db.scalarText("PRAGMA journal_mode=DELETE") != "delete") {
                throw NoteMigrationException("无法合并转换后的笔记数据库日志")
            }
            NoteArchiveReader.validate(db, vendor)
        }
        return NoteWriteResult(active, trash, photos, existing, source.locked, unsupported,
            files.map { (path, src) -> PendingNotePhoto(src, path) })
    }

    /**
     * 写入小米的目录、正文、回收站位置和图片行，依赖原生触发器维护目录计数。
     * @param db 处于事务中的小米库。
     * @param n 已解锁笔记。
     * @param files 待发布的文件路径映射。
     * @return 新增为真，发现已有完整笔记为假。
     */
    private fun xiaomi(db: SQLiteDatabase, n: PortableNote, files: MutableMap<String, File>): Boolean {
        val photoHashes = n.photos.map { it.file.noteDigest("SHA-1") }
        val folder = db.scalarText(
            "SELECT _id FROM note WHERE type=1 AND parent_id=0 AND deletion_tag=0 AND subject=?",
            n.destinationFolder
        )?.toLong() ?: db.add(
            "note", "type" to 1, "parent_id" to 0, "subject" to n.destinationFolder,
            "created_date" to n.folderCreated.orTime(n.created), "modified_date" to n.folderUpdated.orTime(n.updated)
        )
        val parent = if (n.removed > 0) -3L else folder
        val origin = if (n.removed > 0) folder else 0L
        val existing = db.scalarText(
            """SELECT a._id FROM note a WHERE a.type=0 AND a.deletion_tag=0
                AND a.parent_id=? AND a.origin_parent_id=? AND a.created_date=? AND a.modified_date=?
                AND coalesce(a.title,'')=? AND coalesce(a.plain_text,'')=?
                AND (a.parent_id>=0 OR a.moved_date=?) AND
                coalesce((SELECT group_concat(d.content) FROM
                    (SELECT content FROM data WHERE note_id=a._id AND mime_type LIKE 'image/%' ORDER BY _id) d), '')=?""",
            parent.toString(), origin.toString(), n.created.toString(), n.updated.toString(),
            n.title, n.body, n.removed.toString(), photoHashes.joinToString(",")
        )
        if (existing != null) return false
        val id = db.add(
            "note", "type" to 0, "parent_id" to parent, "origin_parent_id" to origin,
            "created_date" to n.created, "modified_date" to n.updated, "moved_date" to n.removed.orTime(n.updated),
            "stick_date" to n.pinned, "title" to n.title, "plain_text" to n.body, "snippet" to n.body
        )
        val body = buildString {
            append(n.body)
            for ((index, photo) in n.photos.withIndex()) {
                val hash = photoHashes[index]
                val key = n.id("image:${photo.key}")
                val bits = UUID.fromString(key).leastSignificantBits
                val number = java.lang.Long.remainderUnsigned(bits, 10_000_000_000)
                val fileId = "%010d.%s".format(Locale.ROOT, number, key.replace("-", "").take(22))
                db.add("data", "note_id" to id, "mime_type" to photo.mime, "content" to hash,
                    "created_date" to n.created, "modified_date" to n.updated, "file_id" to fileId)
                if (isNotEmpty()) append('\n')
                append("☺ $hash<0/></>\r\n\r\n")
                files[hash] = photo.file
            }
        }
        db.add("data", "note_id" to id, "mime_type" to XIAOMI_NOTE_TEXT, "content" to body,
            "created_date" to n.created, "modified_date" to n.updated)
        verify(db.scalarText("SELECT 1 FROM note WHERE _id=? AND parent_id=? AND origin_parent_id=? AND moved_date=?",
            id.toString(), parent.toString(), origin.toString(), n.removed.orTime(n.updated).toString()))
        return true
    }

    /**
     * 写入 OPPO 的 Room 富文本表示、目录与图片外键。
     * @param db 处于事务中的 OPPO 库。
     * @param n 已解锁笔记。
     * @param files 待发布的文件路径映射。
     * @return 新增为真，稳定标识已存在为假。
     */
    private fun oppo(db: SQLiteDatabase, n: PortableNote, files: MutableMap<String, File>): Boolean {
        val id = n.id("note")
        val photoHashes = n.photos.map { it.file.noteDigest("MD5") }
        if (db.scalarText("SELECT 1 FROM rich_notes WHERE local_id=?", id) != null ||
            db.scalarText(
                """SELECT 1 FROM rich_notes n JOIN folders f ON f.guid=n.folder_id
                    WHERE n.create_time=? AND n.update_time=? AND n.recycle_time=? AND n.deleted=0 AND n.encrypted=0
                    AND n.text=? AND coalesce(n.title,'')=? AND f.name=?
                    AND coalesce((SELECT group_concat(a.hash) FROM (SELECT lower(md5) AS hash FROM attachments
                        WHERE rich_note_id=n.local_id ORDER BY hash) a), '')=?""",
                n.created.toString(), n.updated.toString(), n.removed.toString(), n.body, n.title,
                n.destinationFolder, photoHashes.sorted().joinToString(",")
            ) != null
        ) return false
        val folder = n.id("folder")
        if (db.scalarText("SELECT 1 FROM folders WHERE guid=?", folder) == null) {
            db.add("folders", "guid" to folder, "name" to n.destinationFolder, "state" to 0,
                "created_time" to n.folderCreated.orTime(n.created), "modify_time" to n.folderUpdated.orTime(n.updated))
        }
        val rich = n.body.noteHtmlEscape().replace("\n", "<br>")
        val media = n.photos.joinToString("") { photo ->
            val idPhoto = n.id("image:${photo.key}")
            """<div class="media-attachment"><img src="$idPhoto" width="${photo.width}" height="${photo.height}"/></div>"""
        }
        db.add("rich_notes", "local_id" to id, "text" to n.body, "raw_text" to "<div>$rich</div>$media",
            "html_text" to ("<html><head><meta name=\"html_type\" content=\"HTML\">" +
                "<meta name=\"html_version\" content=\"1\"></head><body>$rich$media</body></html>"),
            "folder_id" to folder, "timestamp" to n.updated, "create_time" to n.created,
            "update_time" to n.updated, "top_time" to n.pinned, "recycle_time" to n.removed,
            "title" to n.title, "raw_title" to n.title, "skin_id" to "color_skin_white",
            "alarm_time" to 0, "state" to 0, "deleted" to 0, "version" to 0)
        for ((index, photo) in n.photos.withIndex()) {
            val key = n.id("image:${photo.key}")
            db.add("attachments", "attachment_id" to key, "rich_note_id" to id, "type" to 0, "state" to 0,
                "md5" to photoHashes[index], "width" to photo.width, "height" to photo.height,
                "file_name" to "image.${photo.extension}")
            files["$id/${key}_thumb.png"] = photo.file
        }
        verify(db.scalarText("SELECT 1 FROM rich_notes WHERE local_id=? AND folder_id=? AND recycle_time=?",
            id, folder, n.removed.toString()))
        return true
    }

    /**
     * 生成 vivo 新旧正文、原厂回收站状态、图片引用和预览。
     * @param db 处于事务中的 vivo 库。
     * @param n 已解锁笔记。
     * @param staging 生成预览的应用私有目录。
     * @param files 待发布的文件路径映射。
     * @return 新增为真，稳定标识已存在为假。
     */
    private fun vivo(db: SQLiteDatabase, n: PortableNote, staging: File, files: MutableMap<String, File>): Boolean {
        val guid = n.id("note").replace("-", "")
        val moved = n.removed.orTime(n.updated)
        val recycled = if (n.removed > 0) 2 else 0
        if (db.scalarText("SELECT 1 FROM notestable WHERE guid=?", guid) != null ||
            db.scalarText(
                """SELECT 1 FROM notestable n JOIN notes_folder f ON n.folderID=f._id
                    WHERE n.createtime=? AND n.content_update_time=? AND n.curtimemillis=? AND n.has_passwd=?
                    AND n.state=0 AND n.isEncrypted=0 AND n.move_private=0 AND n.note_title=? AND f.folder_name=?
                    AND n.new_content=? AND (SELECT count(*) FROM notes_picture p WHERE p.noteid=n._id)=0""",
                n.created.toString(), n.updated.toString(), moved.toString(), recycled.toString(),
                n.title, n.destinationFolder, n.body
            ) != null && n.photos.isEmpty()
        ) return false
        val folderKey = n.id("folder").replace("-", "")
        val folder = db.scalarText("SELECT _id FROM notes_folder WHERE guid=?", folderKey)?.toLong()
            ?: db.add("notes_folder", "guid" to folderKey, "auid" to n.id("folder:auid").replace("-", ""),
                "folder_name" to n.destinationFolder, "new_folder_name" to n.destinationFolder,
                "create_time" to n.folderCreated.orTime(n.created), "update_time" to n.folderUpdated.orTime(n.updated),
                "item_order" to 0)
        val lines = n.body.split('\n')
        val xhtml = StringBuilder(lines.joinToString("") { line ->
            val inner = if (line.isEmpty()) "<br/>" else "<span style=\"font-size:16px;\">${line.noteHtmlEscape()}</span>"
            "<p style=\"text-align:left;\">$inner</p>"
        })
        val oldBody = StringBuilder("__END_OF_CONTENT__")
        lines.forEach { oldBody.append("_TAG_OF_NORMAL_").append(it).append("__END_OF_CONTENT__") }
        val newBody = StringBuilder(n.body)
        val names = n.photos.mapIndexed { index, photo ->
            val key = n.id("image:${photo.key}").replace("-", "")
            val stem = "IMG_${stamp(n.created, "yyyyMMdd_HHmmss")}00_${index}_guid($key)_gallery"
            val name = "$stem.${photo.extension}"
            val marker = "__END_OF_PART__${name}__END_OF_PART__"
            oldBody.append(marker).append("__END_OF_CONTENT___TAG_OF_NORMAL___END_OF_CONTENT__")
            newBody.append('\n').append(marker).append('\n')
            xhtml.append("<vnote-image filename=\"$name\"></vnote-image>")
            val preview = preview(staging, photo, key)
            files[name] = photo.file
            files["${stem}_thumb.${photo.extension}"] = preview
            files["${stem}_widget.${photo.extension}"] = preview
            name to key
        }
        val id = db.add("notestable", "date" to stamp(moved, "yyyyMMddHHmmss"), "content" to oldBody.toString(),
            "color" to 101, "has_passwd" to recycled, "curtimemillis" to moved, "createtime" to n.created,
            "content_no_tag" to (n.body + "\n"), "folderID" to folder, "reachable_encrypted_content" to "",
            "new_content" to newBody.toString(), "font_style_position" to
                (if (n.body.isEmpty()) "" else "FONTSIZE,0,${n.body.length},16,-1"),
            "is_stick_top" to (if (n.pinned > 0) 1 else 0), "time_for_top_sort" to n.pinned.orTime(n.updated),
            "note_title" to n.title, "picture_ext_info" to "", "has_photo" to (if (names.isEmpty()) 0 else 1),
            "paper_margin" to byteArrayOf(0, 4, 0, 4), "guid" to guid, "note_book_guid" to folderKey,
            "come_type" to 1, "xhtml_content" to xhtml.toString(),
            "style_configs" to """{"d":{"a":0,"c":"red","s":1},"f":{"a":0,"c":"red","s":0},"s":{"a":0,"c":"red","s":1}}""",
            "content_digest" to n.body.take(140), "attr_update_time" to n.removed.orTime(n.created),
            "content_update_time" to n.updated, "auid" to n.id("note:auid").replace("-", ""))
        for ((index, nameAndKey) in names.withIndex()) {
            val (name, key) = nameAndKey
            val photo = n.photos[index]
            db.add("notes_picture", "noteid" to id, "picture" to name, "guid" to key, "mime" to photo.extension,
                "note_guid" to guid, "create_time" to n.created, "update_time" to n.updated, "scoped_storage" to 1,
                "sort" to index, "auid" to n.id("image:${photo.key}:auid").replace("-", ""), "resource_type" to 3)
        }
        verify(db.scalarText("SELECT 1 FROM notestable WHERE _id=? AND folderID=? AND has_passwd=? AND curtimemillis=?",
            id.toString(), folder.toString(), recycled.toString(), moved.toString()))
        return true
    }

    /**
     * 解码受限尺寸的 vivo 预览并保存到应用缓存。图像原件由调用方单独部署。
     * @param staging 私有输出目录。
     * @param photo 已确认编码和尺寸的原图。
     * @param key 唯一预览文件标识。
     * @return 已编码的预览文件，解码失败时中止整批事务。
     */
    private fun preview(staging: File, photo: NotePhoto, key: String): File {
        var sampleSize = 1
        val edge = maxOf(photo.width, photo.height)
        while (edge / sampleSize > 720) sampleSize *= 2
        val image = BitmapFactory.decodeFile(photo.file.path, BitmapFactory.Options().also { it.inSampleSize = sampleSize })
            ?: throw NoteMigrationException("无法生成笔记图片预览")
        return try {
            val output = File(staging, "$key.${photo.extension}")
            output.outputStream().use {
                val format = if (photo.mime == "image/jpeg") Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG
                if (!image.compress(format, 90, it)) throw NoteMigrationException("无法保存笔记图片预览")
            }
            output
        } finally {
            image.recycle()
        }
    }

    /**
     * 通过 Android SQLite 的参数绑定插入单行，约束值类型并传播事务失败。
     * @param table 代码内固定的表名。
     * @param pairs 字段及其值。
     * @return SQLite 行号。
     */
    private fun SQLiteDatabase.add(table: String, vararg pairs: Pair<String, Any>): Long {
        val values = ContentValues(pairs.size)
        for ((column, value) in pairs) {
            when (value) {
                is String -> values.put(column, value)
                is Int -> values.put(column, value)
                is Long -> values.put(column, value)
                is ByteArray -> values.put(column, value)
                else -> error("不支持的笔记字段类型")
            }
        }
        return insertOrThrow(table, null, values)
    }

    /**
     * 验证刚插入记录的基本关联。失败时要求调用方回滚。
     * @param result 与目标预期状态一致的 SQL 查询结果。
     */
    private fun verify(result: String?) {
        if (result != "1") throw NoteMigrationException("转换后的笔记字段校验失败")
    }

    /**
     * 为 vivo 文件名或本地日期字段生成不含空格的数字字符串。
     * @param millis 源毫秒时间。
     * @param pattern 固定日期格式。
     * @return 使用设备时区的数字时间。
     */
    private fun stamp(millis: Long, pattern: String): String =
        SimpleDateFormat(pattern, Locale.ROOT).apply { timeZone = TimeZone.getDefault() }.format(Date(millis))

    /**
     * 缺失的源时间取回退值。
     * @param fallback 采用的已知时间。
     * @return 保留的正值或回退。
     */
    private fun Long.orTime(fallback: Long): Long = if (this > 0) this else fallback
}
