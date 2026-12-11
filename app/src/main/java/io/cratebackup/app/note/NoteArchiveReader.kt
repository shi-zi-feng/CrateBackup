package io.cratebackup.app.note

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.graphics.BitmapFactory
import java.io.File

/** 该条笔记依赖当前版本无法可靠还原的正文或附件格式。 */
private class UnsupportedNote : Exception()

/** 小米旧式数据库存放正文所用的 MIME 类型。 */
internal const val XIAOMI_NOTE_TEXT = "vnd.android.cursor.item/text_note"

/** 校验和读取已解包的公开笔记。调用方在 IO 线程持有解包目录。 */
internal object NoteArchiveReader {
    /**
     * 校验主库版本、Room 身份和 SQLite 快速检查结果。
     * @param db 待验证的源或目标数据库。
     * @param vendor 由应用版本识别出的兼容格式。
     * @throws IOException 当格式未知或库损坏时抛出安全错误。
     */
    fun validate(db: SQLiteDatabase, vendor: NoteVendor) {
        if (db.version != vendor.schemaVersion || db.scalarText("PRAGMA quick_check(1)") != "ok") {
            throw NoteMigrationException("笔记数据库版本不匹配或完整性检查失败")
        }
        if (vendor == NoteVendor.OPPO &&
            db.scalarText("SELECT identity_hash FROM room_master_table WHERE id=42") != "3c6bbe8453f320e1a83e42092079816b"
        ) {
            throw NoteMigrationException("OPPO 笔记数据库结构不匹配")
        }
    }

    /**
     * 从源库读取公开笔记及图片。查询在解包副本执行，缺失或未知的附件只影响对应笔记。
     * @param root 归档解包根目录。
     * @param dbFile 已校验位于归档内部的主数据库文件。
     * @param vendor 源应用格式。
     * @param checkActive 由恢复任务提供的取消检查。
     * @return 可转换笔记及跳过计数。
     */
    fun read(root: File, dbFile: File, vendor: NoteVendor, checkActive: () -> Unit): NoteReadResult {
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            validate(db, vendor)
            val locked = db.scalarText(
                when (vendor) {
                    NoteVendor.XIAOMI -> """SELECT count(*) FROM note WHERE type=0 AND deletion_tag=0
                        AND (parent_id=-4 OR (parent_id=-3 AND origin_parent_id=-4))"""
                    NoteVendor.OPPO -> """SELECT count(*) FROM rich_notes n LEFT JOIN folders f ON f.guid=n.folder_id
                        WHERE n.deleted=0 AND n.is_preset=0 AND (n.encrypted<>0 OR n.encrypted_pre<>0
                        OR coalesce(n.encryptSysVersion,0)<>0 OR f.encrypted<>0 OR f.encrypted_pre<>0
                        OR coalesce(f.encryptSysVersion,0)<>0 OR f.state=3)"""
                    NoteVendor.VIVO -> """SELECT count(*) FROM notestable WHERE state=0 AND is_default=0
                        AND (isEncrypted<>0 OR move_private<>0 OR has_passwd NOT IN (0,2))"""
                }
            )?.toInt() ?: 0
            val candidates = db.scalarText(
                when (vendor) {
                    NoteVendor.XIAOMI -> "SELECT count(*) FROM note WHERE type=0 AND deletion_tag=0"
                    NoteVendor.OPPO -> "SELECT count(*) FROM rich_notes WHERE deleted=0 AND is_preset=0"
                    NoteVendor.VIVO -> "SELECT count(*) FROM notestable WHERE state=0 AND is_default=0"
                }
            )?.toInt() ?: 0
            val notes = db.rawQuery(
                when (vendor) {
                    NoteVendor.XIAOMI -> """
                        SELECT n.*, f.subject fname,f._id fid,f.created_date fcreated,f.modified_date fupdated
                        FROM note n LEFT JOIN note f ON f.type=1 AND f.deletion_tag=0 AND f.parent_id=0
                         AND f._id=CASE WHEN n.parent_id=-3 THEN n.origin_parent_id ELSE n.parent_id END
                        WHERE n.type=0 AND n.deletion_tag=0 AND
                          (n.parent_id>=0 OR (n.parent_id=-3 AND n.origin_parent_id>=0))
                        ORDER BY n._id
                    """
                    NoteVendor.OPPO -> """
                        SELECT n.*,f.name fname,f.guid fid,f.created_time fcreated,f.modify_time fupdated
                        FROM rich_notes n JOIN folders f ON n.folder_id=f.guid
                        WHERE n.deleted=0 AND n.is_preset=0 AND n.encrypted=0 AND n.encrypted_pre=0
                          AND coalesce(n.encryptSysVersion,0)=0 AND f.encrypted=0 AND f.encrypted_pre=0
                          AND coalesce(f.encryptSysVersion,0)=0 AND f.state<>3 ORDER BY n.local_id
                    """
                    NoteVendor.VIVO -> """
                        SELECT n.*,f.folder_name fname,f.guid fid,f.create_time fcreated,f.update_time fupdated
                        FROM notestable n LEFT JOIN notes_folder f ON n.folderID=f._id
                        WHERE n.state=0 AND n.has_passwd IN (0,2) AND n.isEncrypted=0
                          AND n.move_private=0 AND n.is_default=0 AND (n.folderID=0 OR f.fold_status=1)
                        ORDER BY n._id
                    """
                }, null
            ).use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        checkActive()
                        try {
                            val note = when (vendor) {
                                NoteVendor.XIAOMI -> readXiaomi(root, db, rows)
                                NoteVendor.OPPO -> readOppo(root, db, rows)
                                NoteVendor.VIVO -> readVivo(root, db, rows)
                            }
                            if (note.key.isNotEmpty() && note.created > 0 && note.updated > 0 && note.removed >= 0 &&
                                (note.title.isNotEmpty() || note.body.isNotEmpty() || note.photos.isNotEmpty())) {
                                add(note)
                            }
                        } catch (_: UnsupportedNote) {
                            // 整条跳过可避免在目标留下缺图的便签或失去提醒的记录。
                        }
                    }
                }
            }
            return NoteReadResult(notes, locked, (candidates - locked - notes.size).coerceAtLeast(0))
        }
    }

    /**
     * 解析小米公开笔记、回收站时间和图片 SHA-1 引用。
     * @param root 解包目录。
     * @param db 源数据库。
     * @param row 已过滤锁定状态的源行。
     * @return 保留目录和正文的笔记。
     */
    private fun readXiaomi(root: File, db: SQLiteDatabase, row: Cursor): PortableNote {
        val id = row.text("_id")
        if (row.text("note_content_type") != "common" || row.long("alert_date") != 0L) throw UnsupportedNote()
        val data = db.rawQuery("SELECT _id,mime_type,content FROM data WHERE note_id=? ORDER BY _id", arrayOf(id))
        var rich: String? = null
        val photos = data.use { files ->
            buildList {
                while (files.moveToNext()) {
                    val mime = files.text("mime_type")
                    val value = files.text("content")
                    if (mime == XIAOMI_NOTE_TEXT) {
                        if (rich != null) throw UnsupportedNote()
                        rich = value
                    } else {
                        if (!value.matches(Regex("[a-f0-9]{40}"))) throw UnsupportedNote()
                        val image = photo(root, files.text("_id"), "data_ce/files/attachment/$value", mime)
                        if (image.file.noteDigest("SHA-1") != value) throw UnsupportedNote()
                        add(image)
                    }
                }
            }
        }
        val markup = rich ?: throw UnsupportedNote()
        val checkboxes = Regex(
            """<(?:checkbox\b[^>]*|input\b[^>]*\btype\s*=\s*["']?checkbox\b[^>]*)>""",
            RegexOption.IGNORE_CASE
        )
            .findAll(markup).map { it.value }.toList()
        if (checkboxes.size > 1) throw UnsupportedNote()
        val check = checkboxes.firstOrNull()?.let {
            if (Regex("""\bchecked\b(?!\s*=\s*["']?(?:false|0))""", RegexOption.IGNORE_CASE).containsMatchIn(it)) {
                "☑ "
            } else {
                "☐ "
            }
        }.orEmpty()
        val deleted = row.long("parent_id") == -3L
        val originalFolder = row.long(if (deleted) "origin_parent_id" else "parent_id")
        if (originalFolder > 0 && row.text("fid").isEmpty()) throw UnsupportedNote()
        val removed = if (deleted) row.long("moved_date").takeIf { it > 0 } ?: throw UnsupportedNote() else 0
        return portable(NoteVendor.XIAOMI, row, id, row.text("title"), check + row.text("plain_text"),
            row.long("created_date"), row.long("modified_date"), removed, row.long("stick_date"), photos)
    }

    /**
     * 解析 OPPO 正文及类型为 0 的图片附件。
     * @param root 解包目录。
     * @param db 源数据库。
     * @param row 已核对便签及目录锁定状态的源行。
     * @return 保留逻辑删除时间和图片的便签。
     */
    private fun readOppo(root: File, db: SQLiteDatabase, row: Cursor): PortableNote {
        val id = row.text("local_id")
        if (!isNoteToken(id) || row.long("alarm_time") != 0L) throw UnsupportedNote()
        val photos = db.rawQuery(
            "SELECT attachment_id,type,file_name,md5 FROM attachments WHERE rich_note_id=? ORDER BY attachment_id",
            arrayOf(id)
        ).use { assets ->
            buildList {
                while (assets.moveToNext()) {
                    val key = assets.text("attachment_id")
                    if (!isNoteToken(key) || assets.long("type") != 0L) throw UnsupportedNote()
                    val image = photo(root, key, "data_ce/files/$id/${key}_thumb.png", null)
                    val checksum = assets.text("md5")
                    if (checksum.isNotBlank() && !image.file.noteDigest("MD5").equals(checksum, ignoreCase = true)) {
                        throw UnsupportedNote()
                    }
                    add(image)
                }
            }
        }
        val markup = row.text("html_text")
        val imageTags = Regex("<img\\b", RegexOption.IGNORE_CASE).findAll(markup).count()
        if (imageTags != photos.size || photos.any { !markup.contains(it.key) } ||
            Regex("<(?:audio|video|iframe|canvas)\\b", RegexOption.IGNORE_CASE).containsMatchIn(markup)
        ) throw UnsupportedNote()
        val ordered = photos.sortedBy { markup.indexOf(it.key) }
        return portable(NoteVendor.OPPO, row, id, row.text("title").ifBlank { row.text("raw_title") },
            row.text("text"), row.long("create_time"), row.long("update_time"),
            row.long("recycle_time"), row.long("top_time"), ordered)
    }

    /**
     * 解析 vivo 公开便签及原子笔记图片。正文中的私有标记先与图片清单对应。
     * @param root 解包目录。
     * @param db 源数据库。
     * @param row 已核对口令和加密状态的源行。
     * @return 正文、图片及独立的编辑和删除时间。
     */
    private fun readVivo(root: File, db: SQLiteDatabase, row: Cursor): PortableNote {
        val noteId = row.text("_id")
        if (row.long("has_alarm") != 0L || row.long("has_contact") != 0L || row.long("special_state") != 0L ||
            db.scalarText("SELECT 1 FROM notes_record WHERE noteid=? UNION ALL SELECT 1 FROM resources WHERE note_id=? LIMIT 1", noteId, noteId) != null
        ) throw UnsupportedNote()
        var body = row.text("new_content").ifEmpty { row.text("content_no_tag").removeSuffix("\n") }
        val markers = mutableListOf<String>()
        val photos = db.rawQuery("SELECT guid,picture,mime FROM notes_picture WHERE noteid=? ORDER BY sort,_id", arrayOf(noteId))
            .use { assets ->
                buildList {
                    while (assets.moveToNext()) {
                        val name = assets.text("picture")
                        if (!name.matches(Regex("[A-Za-z0-9_.()-]+")) || name in setOf(".", "..")) throw UnsupportedNote()
                        val marker = "__END_OF_PART__${name}__END_OF_PART__"
                        if (!body.contains(marker)) throw UnsupportedNote()
                        markers += marker
                        val mime = when (assets.text("mime").lowercase()) {
                            "png", "image/png" -> "image/png"
                            "jpg", "jpeg", "image/jpeg" -> "image/jpeg"
                            else -> throw UnsupportedNote()
                        }
                        add(photo(root, assets.text("guid"), "external_data/files/Pictures/.vivoNotes/$name", mime))
                    }
                }
            }
        // 尾部的原厂图片块自带换行，不把这些分隔符加到迁移正文中。
        for (marker in markers.asReversed()) {
            val block = "\n$marker\n"
            body = if (body.endsWith(block)) body.removeSuffix(block) else body.replace(block, "\n").replace(marker, "")
        }
        if ((row.long("has_photo") != 0L) != photos.isNotEmpty() || "__END_OF_PART__" in body ||
            "__END_OF_CONTENT__" in body || "_TAG_OF_" in body) throw UnsupportedNote()
        val moved = row.long("curtimemillis")
        val deleted = row.long("has_passwd") == 2L
        if (deleted && moved <= 0L) throw UnsupportedNote()
        return portable(NoteVendor.VIVO, row, row.text("guid"), row.text("note_title"), body,
            row.long("createtime"), row.long("content_update_time").takeIf { it > 0 } ?: moved,
            if (deleted) moved else 0, if (row.long("is_stick_top") != 0L) row.long("time_for_top_sort") else 0, photos)
    }

    /**
     * 构造通用笔记并统一换行，供三套目标编码器使用。
     * @param vendor 源厂商。
     * @param row 已包含目录别名的源行。
     * @param key 稳定笔记标识。
     * @param title 标题。
     * @param body 正文。
     * @param created 创建时间。
     * @param updated 编辑时间。
     * @param removed 删除时间，普通笔记为零。
     * @param pinned 置顶时间。
     * @param photos 经过校验的附件。
     * @return 可跨厂商转换的一条笔记。
     */
    private fun portable(
        vendor: NoteVendor, row: Cursor, key: String, title: String, body: String,
        created: Long, updated: Long, removed: Long, pinned: Long, photos: List<NotePhoto>
    ): PortableNote = PortableNote(
        vendor, key, row.text("fid").ifBlank { "0" }, row.text("fname").ifBlank { "未分类" },
        row.long("fcreated"), row.long("fupdated"), title, body.replace("\r\n", "\n").replace('\r', '\n'),
        created, updated, removed, pinned, photos
    )

    /**
     * 校验图片路径和实际编码，并读取图像尺寸而不分配整张位图。
     * @param root 解包目录。
     * @param key 附件的稳定标识。
     * @param path 相对解包目录的文件路径。
     * @param mime 若已知则要求文件头与该 MIME 一致。
     * @return 可供目标应用使用的原始图片。
     */
    private fun photo(root: File, key: String, path: String, mime: String?): NotePhoto {
        val base = root.canonicalFile
        val file = File(base, path)
        if (file.absoluteFile != file.canonicalFile || !file.isFile || file.length() == 0L) throw UnsupportedNote()
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        val actual = options.outMimeType
        if (actual !in setOf("image/jpeg", "image/png") || (mime != null && actual != mime) ||
            options.outWidth <= 0 || options.outHeight <= 0 || key.isBlank()) throw UnsupportedNote()
        return NotePhoto(key, file, requireNotNull(actual), options.outWidth, options.outHeight)
    }

    /**
     * 约束从数据库读取的路径片段，避免将未知格式的标识拼入路径。
     * @param value 来源标识。
     * @return 可作为一个安全路径片段时为真。
     */
    private fun isNoteToken(value: String): Boolean = value.matches(Regex("[A-Za-z0-9_-]{1,96}"))
}

/**
 * 按指定列读取源游标的字符串，SQL 空值视为空字符串。
 * @param name 列名。
 * @return 字符串值。
 */
internal fun Cursor.text(name: String): String = getString(getColumnIndexOrThrow(name)).orEmpty()

/**
 * 按指定列读取源游标的整数，SQL 空值视为零。
 * @param name 列名。
 * @return 整数值。
 */
private fun Cursor.long(name: String): Long = getLong(getColumnIndexOrThrow(name))

/**
 * 执行带绑定参数的只读查询并返回第一个字段，不保留游标。
 * @param query SQL 查询。
 * @param args 作为字符串绑定的参数。
 * @return 第一行的第一列或空。
 */
internal fun SQLiteDatabase.scalarText(query: String, vararg args: String): String? =
    rawQuery(query, arrayOf(*args)).use { if (it.moveToFirst()) it.getString(0) else null }
