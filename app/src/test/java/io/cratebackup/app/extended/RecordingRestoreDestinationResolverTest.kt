package io.cratebackup.app.extended

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 验证常见厂商标识映射到录音恢复目录的规则，避免跨品牌恢复时回退到错误目录。
 */
class RecordingRestoreDestinationResolverTest {

    /**
     * 验证 OPPO 与 OPLUS 标识映射至 OPPO 系录音机使用的目录，并避免将 OnePlus 品牌误判为 OPPO。
     */
    @Test
    fun resolvesOppoAndOplusIdentifiers() {
        assertEquals(
            RecordingRestoreDestinationResolver.OPPO_RELATIVE_PATH,
            RecordingRestoreDestinationResolver.resolveRelativePath("OPPO", "OPPO")
        )
        assertEquals(
            RecordingRestoreDestinationResolver.OPPO_RELATIVE_PATH,
            RecordingRestoreDestinationResolver.resolveRelativePath("OPLUS", "OPLUS")
        )
        assertEquals(
            RecordingRestoreDestinationResolver.GENERIC_RELATIVE_PATH,
            RecordingRestoreDestinationResolver.resolveRelativePath("OnePlus", "OnePlus")
        )
    }

    /**
     * 验证 vivo 与 iQOO 标识统一映射至 vivo 系录音目录。
     */
    @Test
    fun resolvesVivoAndIqooIdentifiers() {
        assertEquals(
            RecordingRestoreDestinationResolver.VIVO_RELATIVE_PATH,
            RecordingRestoreDestinationResolver.resolveRelativePath("vivo", "vivo")
        )
        assertEquals(
            RecordingRestoreDestinationResolver.VIVO_RELATIVE_PATH,
            RecordingRestoreDestinationResolver.resolveRelativePath("", "iQOO")
        )
    }

    /**
     * 验证 OPPO 原生分类的识别与缺省分类，防止外品牌录音落到录音机列表未使用的目录。
     */
    @Test
    fun resolvesOppoRecorderCategory() {
        assertEquals("Standard Recordings", RecordingRestoreDestinationResolver.oppoCategory(""))
        assertEquals("Standard Recordings", RecordingRestoreDestinationResolver.oppoCategory("Record/旧录音"))
        assertEquals("Call Recordings", RecordingRestoreDestinationResolver.oppoCategory("Recordings/call recordings"))
        assertEquals("Meeting Recordings", RecordingRestoreDestinationResolver.oppoCategory("Meeting Recordings"))
        assertEquals("Interview Recordings", RecordingRestoreDestinationResolver.oppoCategory("Interview Recordings"))
    }

    /**
     * 验证 Xiaomi、Redmi 与 POCO 仅在 Root 模式使用录音机目录，防止普通模式误写受限目录。
     */
    @Test
    fun resolvesXiaomiFamilyIdentifiersAccordingToRootMode() {
        listOf("Xiaomi", "Redmi", "POCO").forEach { identifier ->
            assertEquals(
                RecordingRestoreDestinationResolver.GENERIC_RELATIVE_PATH,
                RecordingRestoreDestinationResolver.resolveRelativePath(identifier, identifier)
            )
            assertEquals(
                "Android/data/com.android.soundrecorder/files/",
                RecordingRestoreDestinationResolver.resolveRelativePath(identifier, identifier, useRoot = true)
            )
        }
    }

    /** 验证 Root 模式下其他品牌仍使用自己的路径，防止特权写入被应用到错误的目标设备。 */
    @Test
    fun keepsOtherBrandDestinationsInRootMode() {
        assertEquals(
            RecordingRestoreDestinationResolver.OPPO_RELATIVE_PATH,
            RecordingRestoreDestinationResolver.resolveRelativePath("OPPO", "OPPO", useRoot = true)
        )
        assertEquals(
            RecordingRestoreDestinationResolver.VIVO_RELATIVE_PATH,
            RecordingRestoreDestinationResolver.resolveRelativePath("vivo", "iQOO", useRoot = true)
        )
        assertEquals(
            RecordingRestoreDestinationResolver.GENERIC_RELATIVE_PATH,
            RecordingRestoreDestinationResolver.resolveRelativePath("Samsung", "Galaxy", useRoot = true)
        )
    }

    /**
     * 验证空值、未知厂商及大小写差异均安全映射至通用目录。
     */
    @Test
    fun unknownOrMissingIdentifiersUseGenericDirectory() {
        assertEquals(
            RecordingRestoreDestinationResolver.GENERIC_RELATIVE_PATH,
            RecordingRestoreDestinationResolver.resolveRelativePath(null, null)
        )
        assertEquals(
            RecordingRestoreDestinationResolver.GENERIC_RELATIVE_PATH,
            RecordingRestoreDestinationResolver.resolveRelativePath("Samsung", "Galaxy")
        )
    }
}
