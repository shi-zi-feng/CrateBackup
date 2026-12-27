package io.cratebackup.app.data

import io.cratebackup.app.domain.ExtendedDataType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 验证扩展数据选择持久化名称的安全解析和历史类型兼容。
 *
 * 回归风险：升级后若旧合并相册类型未展开，用户上次勾选的照片与视频会在再次备份时丢失。
 */
class BackupSelectionStoreTest {

    /**
     * 验证合法枚举忽略大小写、未知值被忽略且历史相册合并项恢复为照片与视频。
     *
     * 回归风险：损坏或未来版本写入的类型若造成解析异常，会让备份选择页无法恢复。
     */
    @Test
    fun decodeExtendedTypes_ignoresUnknownNamesAndExpandsLegacyMedia() {
        val actual = BackupSelectionStore.decodeExtendedTypes(
            setOf("contacts", "PHOTOS_VIDEOS", "not-a-type", " ")
        )

        assertEquals(
            setOf(ExtendedDataType.CONTACTS, ExtendedDataType.PHOTOS, ExtendedDataType.VIDEOS),
            actual
        )
    }

    /**
     * 验证合法的独立类型原样保留，手动清空时可由空集合覆盖旧选择。
     *
     * 回归风险：清空选择后若空集合被误当作缺省值，下一次启动会重新勾选旧项目。
     */
    @Test
    fun decodeExtendedTypes_keepsIndependentTypesAndReturnsEmptyForClearedSelection() {
        assertEquals(
            setOf(ExtendedDataType.FILES, ExtendedDataType.NOTES),
            BackupSelectionStore.decodeExtendedTypes(setOf("FILES", "NOTES"))
        )
        assertEquals(emptySet<ExtendedDataType>(), BackupSelectionStore.decodeExtendedTypes(emptySet()))
    }
}
