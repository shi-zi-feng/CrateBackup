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

    /**
     * 验证笔记正文编解码（复选框、OPPO 节点校验、vivo 占位标记精确剥离与 HTML 转义）行为一致。
     *
     * 回归风险：复选框误识别、HTML 属性引号未转义或 vivo 残留标记导致错误写入目标库。
     */
    @Test
    fun noteCodecHandlesMarkersCheckboxesAndEscaping() {
        assertEquals("", NativeNoteCodec.parseXiaomiCheckbox("<div>普通文本</div>"))
        assertEquals("☑ ", NativeNoteCodec.parseXiaomiCheckbox("<checkbox checked/>"))
        assertEquals("☐ ", NativeNoteCodec.parseXiaomiCheckbox("<input type=\"checkbox\" checked=\"false\">"))
        assertNull(NativeNoteCodec.parseXiaomiCheckbox("<checkbox/><checkbox/>"))

        assertEquals(
            listOf(1, 0),
            NativeNoteCodec.validateAndOrderOppoHtml("<img src=\"b\"/><img src=\"a\"/>", listOf("a", "b"))
        )
        assertNull(NativeNoteCodec.validateAndOrderOppoHtml("<video src=\"x\"/>", emptyList()))

        val marker = "__END_OF_PART__IMG_1.jpg__END_OF_PART__"
        assertEquals("正文", NativeNoteCodec.stripVivoMarkers("正文\n$marker\n", listOf(marker), hasPhotoFlag = true))
        assertNull(NativeNoteCodec.stripVivoMarkers("正文 __END_OF_PART__残留", emptyList(), hasPhotoFlag = false))

        assertEquals("&lt;&quot;&amp;&quot;&#39;&gt;", "<\"&\"'>".noteHtmlEscape())
        val longBody = "甲".repeat(300)
        assertEquals(200, NativeNoteCodec.encodeXiaomi(longBody, emptyList()).snippet.length)
    }
}
