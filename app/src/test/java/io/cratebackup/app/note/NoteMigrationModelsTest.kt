package io.cratebackup.app.note

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 锁定跨品牌路由和去重标识的行为，避免设备识别或源主键碰撞造成错误写入。 */
class NoteMigrationModelsTest {
    /**
     * 验证品牌优先、厂商兜底和未知设备回退，防止对未验证系统发起厂商迁移。
     */
    @Test
    fun deviceIdentificationUsesBrandThenManufacturer() {
        assertEquals(NoteVendor.VIVO, NoteVendor.forDevice("iQOO", "vivo"))
        assertEquals(NoteVendor.OPPO, NoteVendor.forDevice("unknown", "OPPO"))
        assertEquals(NoteVendor.XIAOMI, NoteVendor.forDevice("Redmi", "Xiaomi"))
        assertNull(NoteVendor.forDevice("unknown", "unknown"))
    }

    /**
     * 验证同一来源目录有稳定标识，同时不混用不同笔记、厂商或附件。
     */
    @Test
    fun stableIdentifiersSeparateNotesAndAttachments() {
        val note = PortableNote(NoteVendor.VIVO, "a", "folder", "笔记本", 1, 2, "标题", "正文",
            3, 4, 0, 0, emptyList())
        val sibling = note.copy(key = "b", created = 5)
        assertEquals(note.id("folder"), sibling.id("folder"))
        assertEquals(note.id("folder:auid"), sibling.id("folder:auid"))
        assertNotEquals(note.id("note"), sibling.id("note"))
        assertNotEquals(note.id("note"), note.copy(vendor = NoteVendor.OPPO).id("note"))
        assertNotEquals(note.id("image:1"), note.id("image:2"))
        assertEquals(note.id("note"), note.copy(title = "编辑标题", updated = 9).id("note"))
    }
}
