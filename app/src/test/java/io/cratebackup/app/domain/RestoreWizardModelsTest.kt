package io.cratebackup.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 三步式专项恢复向导领域模型 [RestoreScope]、[RestoreScopeSummary] 与过滤/分组工具函数的单元测试。
 *
 * 重点覆盖应用归档、相册照片视频归档与其他扩展数据归档的分类准确度、体积统计、
 * 空批次与局部缺失时的可用性状态判断，以及目录标签提取兜底行为，防止向导第 2/3 步出现误过滤回归。
 */
class RestoreWizardModelsTest {

    /**
     * 构造用于单元测试的精简 [ArchiveRecord] 样本。
     *
     * @param id 归档唯一 ID。
     * @param appName 显示名称。
     * @param sizeBytes 归档体积（字节）。
     * @param isExtendedData 是否为扩展数据。
     * @param extendedDataType 扩展数据类型枚举。
     * @param archivePath 模拟归档路径。
     * @param note 可选用户备注。
     * @return 构造完成的 [ArchiveRecord]。
     */
    private fun sampleArchive(
        id: String,
        appName: String = "测试应用",
        sizeBytes: Long = 1024L,
        isExtendedData: Boolean = false,
        extendedDataType: ExtendedDataType? = null,
        archivePath: String = "/storage/emulated/0/CrateBackup/archives/$id.crate",
        note: String = ""
    ): ArchiveRecord = ArchiveRecord(
        id = id,
        packageName = if (isExtendedData) "ext.$id" else "com.example.$id",
        appName = appName,
        versionName = "1.0.0",
        backupMode = BackupMode.ROOT,
        archivePath = archivePath,
        archiveSizeBytes = sizeBytes,
        blake3Hash = "deadbeef",
        encrypted = false,
        createdAtEpochMs = 1_735_000_000_000L,
        compressionLevel = CompressionLevel.BALANCED,
        isExtendedData = isExtendedData,
        extendedDataType = extendedDataType,
        note = note
    )

    /**
     * 验证混合批次（应用 + 相册照片视频 + 多种扩展数据）下 [buildRestoreScopeSummary] 的计数、体积与子类型映射完全准确。
     */
    @Test
    fun buildRestoreScopeSummary_mixedBatch_aggregatesAllFourScopesAccurately() {
        val archives = listOf(
            sampleArchive("app1", "微信", sizeBytes = 500_000L),
            sampleArchive("app2", "音乐", sizeBytes = 300_000L),
            sampleArchive(
                id = "media1",
                appName = "相册照片与视频",
                sizeBytes = 2_000_000L,
                isExtendedData = true,
                extendedDataType = ExtendedDataType.PHOTOS_VIDEOS
            ),
            sampleArchive(
                id = "ext_contacts",
                appName = "联系人",
                sizeBytes = 50_000L,
                isExtendedData = true,
                extendedDataType = ExtendedDataType.CONTACTS
            ),
            sampleArchive(
                id = "ext_wifi",
                appName = "Wi-Fi 配置",
                sizeBytes = 10_000L,
                isExtendedData = true,
                extendedDataType = ExtendedDataType.WIFI_CONFIG
            )
        )

        val summary = archives.buildRestoreScopeSummary()

        assertEquals(5, summary.totalCount)
        assertEquals(2_860_000L, summary.totalBytes)
        assertEquals(2, summary.appCount)
        assertEquals(800_000L, summary.appBytes)
        assertEquals(1, summary.mediaCount)
        assertEquals(2_000_000L, summary.mediaBytes)
        assertEquals(2, summary.otherExtendedCount)
        assertEquals(60_000L, summary.otherExtendedBytes)
        assertEquals(
            mapOf(ExtendedDataType.CONTACTS to 1, ExtendedDataType.WIFI_CONFIG to 1),
            summary.extendedTypeCounts
        )
        assertEquals(RestoreScope.entries, summary.availableScopes())
    }

    /**
     * 验证批次仅含应用归档时，「仅恢复相册照片与视频」与「仅恢复其他扩展数据」正确标记为不可用。
     */
    @Test
    fun buildRestoreScopeSummary_appsOnlyBatch_marksMediaAndExtendedUnavailable() {
        val archives = listOf(
            sampleArchive("app1", sizeBytes = 4096L)
        )

        val summary = archives.buildRestoreScopeSummary()

        assertTrue(summary.statsFor(RestoreScope.ALL).available)
        assertTrue(summary.statsFor(RestoreScope.APPS_ONLY).available)
        assertFalse(summary.statsFor(RestoreScope.MEDIA_ONLY).available)
        assertFalse(summary.statsFor(RestoreScope.EXTENDED_ONLY).available)
        assertEquals(listOf(RestoreScope.ALL, RestoreScope.APPS_ONLY), summary.availableScopes())
    }

    /**
     * 验证空批次不会抛异常且所有范围均标记为不可用、总字节为 0。
     */
    @Test
    fun buildRestoreScopeSummary_emptyBatch_returnsZeroAndUnavailable() {
        val summary = emptyList<ArchiveRecord>().buildRestoreScopeSummary()

        assertEquals(0, summary.totalCount)
        assertEquals(0L, summary.totalBytes)
        assertTrue(summary.availableScopes().isEmpty())
        RestoreScope.entries.forEach { scope ->
            val stats = summary.statsFor(scope)
            assertFalse(stats.available)
            assertEquals(0, stats.itemCount)
            assertEquals(0L, stats.totalBytes)
        }
    }

    /**
     * 验证 [filterByRestoreScope] 对四类恢复范围的过滤结果互不串类且保持原顺序。
     */
    @Test
    fun filterByRestoreScope_filtersEachCategoryStrictly() {
        val app = sampleArchive("app1")
        val media = sampleArchive(
            id = "media1",
            isExtendedData = true,
            extendedDataType = ExtendedDataType.PHOTOS_VIDEOS
        )
        val sms = sampleArchive(
            id = "sms1",
            isExtendedData = true,
            extendedDataType = ExtendedDataType.SMS
        )
        val notes = sampleArchive(
            id = "notes1",
            isExtendedData = true,
            extendedDataType = ExtendedDataType.NOTES
        )
        val all = listOf(app, media, sms, notes)

        assertEquals(listOf("app1", "media1", "sms1", "notes1"), all.filterByRestoreScope(RestoreScope.ALL).map { it.id })
        assertEquals(listOf("app1"), all.filterByRestoreScope(RestoreScope.APPS_ONLY).map { it.id })
        assertEquals(listOf("media1"), all.filterByRestoreScope(RestoreScope.MEDIA_ONLY).map { it.id })
        assertEquals(listOf("sms1", "notes1"), all.filterByRestoreScope(RestoreScope.EXTENDED_ONLY).map { it.id })
        assertTrue(media.isMediaArchive())
        assertFalse(media.isOtherExtendedArchive())
        assertFalse(sms.isMediaArchive())
        assertTrue(sms.isOtherExtendedArchive())
    }

    /**
     * 验证 [extractFolderGroupLabel] 按「备注目录 -> 路径父目录 -> 类型默认标签」优先级正确提取分组名称。
     */
    @Test
    fun extractFolderGroupLabel_respectsNotePathAndTypeFallbackOrder() {
        val fromNote = sampleArchive(
            id = "m1",
            isExtendedData = true,
            extendedDataType = ExtendedDataType.PHOTOS_VIDEOS,
            note = "DCIM/Camera/"
        )
        val fromPath = sampleArchive(
            id = "m2",
            isExtendedData = true,
            extendedDataType = ExtendedDataType.PHOTOS_VIDEOS,
            archivePath = "/storage/emulated/0/CrateBackup/Screenshots/photos.crate"
        )
        val fromFallback = sampleArchive(
            id = "m3",
            isExtendedData = true,
            extendedDataType = ExtendedDataType.PHOTOS_VIDEOS,
            archivePath = "/storage/emulated/0/CrateBackup/archives/photos.crate"
        )

        assertEquals("Camera", fromNote.extractFolderGroupLabel())
        assertEquals("Screenshots", fromPath.extractFolderGroupLabel())
        assertEquals("默认相册", fromFallback.extractFolderGroupLabel())
    }
}
