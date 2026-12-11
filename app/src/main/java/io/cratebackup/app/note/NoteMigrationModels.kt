package io.cratebackup.app.note

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * 已完成真机格式验证的便签版本。设备识别只接受这些厂商和版本。
 *
 * @property label 用于恢复结果和导入目录的厂商名。
 * @property packageName 原厂笔记包名。
 * @property versionName 真机验证的应用版本。
 * @property databaseName CE 数据区中的主库文件名。
 * @property schemaVersion SQLite 的 user_version。
 */
internal enum class NoteVendor(
    val label: String,
    val packageName: String,
    val versionName: String,
    val databaseName: String,
    val schemaVersion: Int
) {
    /** 小米 8.6.0 的旧式便签库。 */
    XIAOMI("小米", "com.miui.notes", "8.6.0", "note.db", 46),

    /** OPPO 14.4.28 的 Room 富文本库。 */
    OPPO("OPPO", "com.coloros.note", "14.4.28", "nearme_note.db", 38),

    /** vivo 5.4.5.107 的原子笔记库。 */
    VIVO("vivo", "com.android.notes", "5.4.5.107", "notes.db", 225);

    companion object {
        /**
         * 从可信的系统品牌和厂商属性识别目标。
         * @param brand 设备品牌，系统未提供时为空。
         * @param manufacturer 设备厂商，系统未提供时为空。
         * @return 已验证的原厂笔记类型，其他设备返回空。
         */
        fun forDevice(brand: String?, manufacturer: String?): NoteVendor? {
            /**
             * 用系统属性的固定拼写查找原厂应用。
             * @param value 允许缺失的系统属性。
             * @return 匹配的厂商，无法识别时为空。
             */
            fun match(value: String?) = when (value?.trim()?.lowercase(Locale.ROOT)) {
                "xiaomi", "redmi", "poco" -> XIAOMI
                "oppo", "oplus", "realme", "oneplus" -> OPPO
                "vivo", "iqoo" -> VIVO
                else -> null
            }
            return match(brand) ?: match(manufacturer)
        }
    }
}

/**
 * 一张已验证的源 JPEG 或 PNG。文件仅存在于归档解包目录中，由恢复任务管理生命周期。
 * @property key 源数据库内的稳定图片标识。
 * @property file 归档内的图像原件。
 * @property mime 图片 MIME 类型。
 * @property width 像素宽度。
 * @property height 像素高度。
 */
internal data class NotePhoto(
    val key: String,
    val file: File,
    val mime: String,
    val width: Int,
    val height: Int
) {
    /** 目标附件文件使用的扩展名。 */
    val extension: String get() = if (mime == "image/jpeg") "jpg" else "png"
}

/**
 * 已过滤私密状态的公开笔记，时间统一使用 Unix 毫秒。
 * @property vendor 来源厂商。
 * @property key 源笔记标识。
 * @property folderKey 源目录标识。
 * @property folderName 原目录名。
 * @property folderCreated 原目录创建时间。
 * @property folderUpdated 原目录修改时间。
 * @property title 标题。
 * @property body 可跨厂商显示的正文。
 * @property created 笔记创建时间。
 * @property updated 笔记最后编辑时间。
 * @property removed 进入回收站的时间，普通笔记为零。
 * @property pinned 置顶时间，未置顶为零。
 * @property photos 已核实关联的图片，按源顺序排列。
 */
internal data class PortableNote(
    val vendor: NoteVendor,
    val key: String,
    val folderKey: String,
    val folderName: String,
    val folderCreated: Long,
    val folderUpdated: Long,
    val title: String,
    val body: String,
    val created: Long,
    val updated: Long,
    val removed: Long,
    val pinned: Long,
    val photos: List<NotePhoto>
) {
    /** 导入目录保留来源及原目录名。 */
    val destinationFolder: String get() = "${vendor.label} 导入 · $folderName"

    /**
     * 生成可重跑的稳定目标 UUID，目录和笔记分域。
     * @param part 标识用途，例如 note、folder 或具体附件。
     * @return 与设备路径和目标主键无关的 UUID。
     */
    fun id(part: String): String {
        val identity = if (part.substringBefore(':') == "folder") "$folderKey:$folderCreated" else "$key:$created"
        return UUID.nameUUIDFromBytes("${vendor.packageName}:${vendor.schemaVersion}:$part:$identity".toByteArray(Charsets.UTF_8))
            .toString()
    }
}

/**
 * 在真实目标库副本中生成的待发布图片。
 * @property source 解包原件或应用生成的预览文件。
 * @property path 相对于目标笔记图片根目录的路径。
 */
internal data class PendingNotePhoto(val source: File, val path: String)

/**
 * 读取阶段的统计。公开笔记由适配器逐条校验，未知格式或缺失附件时整条跳过。
 * @property notes 可转换的公开笔记。
 * @property locked 已跳过的锁定笔记数。
 * @property unsupported 已跳过的不支持记录数。
 */
internal data class NoteReadResult(val notes: List<PortableNote>, val locked: Int, val unsupported: Int)

/**
 * 迁移结果，可在恢复 UI 中直接显示，内容只包含计数。
 * @property active 新增普通笔记数。
 * @property trash 新增回收站笔记数。
 * @property photos 新增笔记原始图片数。
 * @property existing 已存在的笔记数。
 * @property locked 跳过的锁定笔记数。
 * @property unsupported 跳过的未知或不完整记录数。
 * @property files 需要与数据库一起发布的目标媒体。
 */
internal data class NoteWriteResult(
    val active: Int,
    val trash: Int,
    val photos: Int,
    val existing: Int,
    val locked: Int,
    val unsupported: Int,
    val files: List<PendingNotePhoto>
) {
    /** 是否至少恢复了一条笔记，或目标库已存在可迁移的笔记。 */
    val hasRestoredNotes: Boolean get() = active + trash + existing > 0

    /**
     * 格式化恢复结果。
     * @return 仅包含计数和结果的中文提示。
     */
    fun message(): String {
        val status = if (hasRestoredNotes) "笔记迁移完成。" else "没有可迁移的公开笔记。"
        return "${status}新增普通笔记 $active 条，回收站 $trash 条，图片 $photos 张。" +
            " 已存在 $existing 条，跳过锁定 $locked 条、其他不支持 $unsupported 条。"
    }
}

/**
 * 可直接向恢复界面展示的迁移失败。
 * @param message 固定提示或已验证的厂商版本信息，禁止包含文件路径、SQL 和正文。
 */
internal class NoteMigrationException(message: String) : IOException(message)

/**
 * 分块计算文件摘要，在迁移 IO 协程中调用，读失败由上层中止迁移。
 * @param algorithm JCA 摘要名称。
 * @return 小写十六进制摘要。
 */
internal fun File.noteDigest(algorithm: String): String {
    val digest = MessageDigest.getInstance(algorithm)
    inputStream().buffered().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val size = input.read(buffer)
            if (size < 0) break
            digest.update(buffer, 0, size)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
}

/**
 * 将公开正文编码为目标编辑器的 HTML 文本，保持换行和字面标记。
 * @return 可以放进 HTML 文本节点的字符串。
 */
internal fun String.noteHtmlEscape(): String =
    replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
