package io.cratebackup.app.extended

import io.cratebackup.app.data.ExtendedDataSourceStore
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.GalleryManifest
import io.cratebackup.app.domain.GalleryManifestFolderEntry
import io.cratebackup.app.domain.MediaFolderBucket
import io.cratebackup.app.domain.MediaKind
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 扩展媒体领域模型、文件夹过滤规则与 `gallery_manifest.json` 兼容性单元测试。
 */
@Suppress("DEPRECATION")
class ExtendedMediaModelsAndFilterTest {

    /**
     * 验证 [ExtendedDataType] 拆出 `PHOTOS` 与 `VIDEOS` 后，`selectableEntries` 过滤掉旧版 `PHOTOS_VIDEOS`，
     * 同时保留历史兼容解析和展开，并确认文件归档属于单独可选的扩展类型。
     *
     * 回归风险：旧版归档的 `PHOTOS_VIDEOS` 反序列化失败，或新建备份页面重复展示旧版合并卡片。
     */
    @Test
    fun extendedDataTypeSplitsPhotosAndVideosWhileKeepingLegacyCompatibility() {
        val selectable = ExtendedDataType.selectableEntries
        assertTrue(ExtendedDataType.PHOTOS in selectable)
        assertTrue(ExtendedDataType.VIDEOS in selectable)
        assertTrue(ExtendedDataType.FILES in selectable)
        assertFalse(ExtendedDataType.PHOTOS_VIDEOS in selectable)
        assertEquals(10, selectable.size)

        assertTrue(ExtendedDataType.PHOTOS_VIDEOS.isLegacyAlias)
        assertFalse(ExtendedDataType.PHOTOS.isLegacyAlias)
        assertTrue(ExtendedDataType.PHOTOS.isMediaType)
        assertTrue(ExtendedDataType.VIDEOS.isMediaType)
        assertFalse(ExtendedDataType.FILES.isMediaType)

        assertEquals(
            listOf(ExtendedDataType.PHOTOS, ExtendedDataType.VIDEOS),
            ExtendedDataType.expandLegacyType(ExtendedDataType.PHOTOS_VIDEOS)
        )
        assertEquals(
            ExtendedDataType.PHOTOS_VIDEOS,
            ExtendedDataType.fromSerializedNameOrNull("PHOTOS_VIDEOS")
        )
        assertEquals(
            ExtendedDataType.PHOTOS,
            ExtendedDataType.fromSerializedNameOrNull("photos")
        )
        assertNull(ExtendedDataType.fromSerializedNameOrNull("UNKNOWN_TYPE"))
    }

    /**
     * 验证相册文件夹相对路径规范化、白名单/排除集匹配及 `ExtendedDataSourceStore` 排除集序列化往返。
     *
     * 回归风险：尾部斜杠差异导致勾选过滤失效，或用户取消勾选全部文件夹时误退回全量备份。
     */
    @Test
    fun folderNormalizationAndSelectionFilteringWorkAccurately() {
        assertEquals("DCIM/Camera", ExtendedFileOperations.normalizeRelativeFolderPath("DCIM/Camera/"))
        assertEquals("Pictures/WeChat", ExtendedFileOperations.normalizeRelativeFolderPath("\\Pictures\\WeChat\\"))
        assertEquals("Camera", ExtendedFileOperations.extractFolderDisplayName("DCIM/Camera"))
        assertEquals("根目录", ExtendedFileOperations.extractFolderDisplayName(""))

        // 排除集模式：仅排除 Screenshots，Camera 保持选中
        val excluded = setOf("Pictures/Screenshots/")
        assertTrue(ExtendedFileOperations.matchesSelectedFolders("DCIM/Camera/", null, excluded))
        assertFalse(ExtendedFileOperations.matchesSelectedFolders("Pictures/Screenshots", null, excluded))

        // 白名单模式：空集合表示全部不选，绝不回退全选
        assertFalse(ExtendedFileOperations.matchesSelectedFolders("DCIM/Camera", emptySet(), emptySet()))
        assertTrue(ExtendedFileOperations.matchesSelectedFolders("DCIM/Camera/", setOf("DCIM/Camera"), emptySet()))

        // 持久化 JSON 往返与有效勾选文件夹计算
        val serialized = ExtendedDataSourceStore.serializeExcludedFoldersJson(setOf("Pictures/Screenshots/", "Download/"))
        val restored = ExtendedDataSourceStore.parseExcludedFoldersJson(serialized)
        assertEquals(setOf("Download", "Pictures/Screenshots"), restored)

        val buckets = listOf(
            MediaFolderBucket("DCIM/Camera", "Camera", "DCIM/Camera", MediaKind.PHOTOS, 10, 1000L),
            MediaFolderBucket("Pictures/Screenshots", "Screenshots", "Pictures/Screenshots", MediaKind.PHOTOS, 5, 500L),
            MediaFolderBucket("Download", "Download", "Download", MediaKind.PHOTOS, 2, 200L)
        )
        assertEquals(
            setOf("DCIM/Camera"),
            ExtendedDataSourceStore.effectiveSelectedFolders(buckets, restored)
        )
    }

    /**
     * 验证 `gallery_manifest.json` v2 序列化、双分类合并（先备份照片再备份视频）及 v1 历史清单向后兼容解析。
     *
     * 回归风险：先后备份照片与视频时后者覆盖前者清单，或无法解析旧版归档中的 v1 `gallery_manifest.json`。
     */
    @Test
    fun galleryManifestSupportsV2MergeAndV1BackwardCompatibility() {
        val photoManifest = GalleryManifest(
            imageCount = 3,
            imageTotalBytes = 30_000L,
            authorizedImages = true,
            selectedPhotoFolders = listOf("DCIM/Camera"),
            folders = listOf(
                GalleryManifestFolderEntry("DCIM/Camera", "Camera", MediaKind.PHOTOS, 3, 30_000L)
            ),
            exportedAtEpochMs = 1_700_000_000_000L
        )
        val videoManifest = GalleryManifest(
            videoCount = 2,
            videoTotalBytes = 200_000L,
            authorizedVideos = true,
            selectedVideoFolders = listOf("Movies/Clips"),
            folders = listOf(
                GalleryManifestFolderEntry("Movies/Clips", "Clips", MediaKind.VIDEOS, 2, 200_000L)
            ),
            exportedAtEpochMs = 1_700_000_001_000L
        )

        val merged = photoManifest.mergeKind(MediaKind.VIDEOS, videoManifest)
        val roundTripped = GalleryManifest.fromJsonString(merged.toJsonString())
        assertEquals(GalleryManifest.CURRENT_SCHEMA_VERSION, roundTripped.schemaVersion)
        assertEquals(3, roundTripped.imageCount)
        assertEquals(2, roundTripped.videoCount)
        assertEquals(30_000L, roundTripped.imageTotalBytes)
        assertEquals(200_000L, roundTripped.videoTotalBytes)
        assertTrue(roundTripped.authorizedImages)
        assertTrue(roundTripped.authorizedVideos)
        assertEquals(listOf("DCIM/Camera"), roundTripped.selectedPhotoFolders)
        assertEquals(listOf("Movies/Clips"), roundTripped.selectedVideoFolders)
        assertEquals(2, roundTripped.folders.size)

        // 验证旧版 v1 清单解析兼容性
        val v1Json = """
            {
              "imageCount": 42,
              "videoCount": 5,
              "authorizedImages": true,
              "authorizedVideos": true,
              "exportedAtEpochMs": 1699999999000
            }
        """.trimIndent()
        val parsedV1 = GalleryManifest.fromJsonString(v1Json)
        assertEquals(1, parsedV1.schemaVersion)
        assertEquals(42, parsedV1.imageCount)
        assertEquals(5, parsedV1.videoCount)
        assertTrue(parsedV1.folders.isEmpty())
    }

    /**
     * 验证按文件夹细选恢复时，[ExtendedArchiveContent.collectRestorableMediaFiles] 仅收集目标文件夹内的媒体文件。
     *
     * 回归风险：按文件夹恢复时未过滤相对子目录，导致未勾选的相册文件夹也被全部还原。
     */
    @Test
    fun selectiveMediaRestoreOnlyCollectsCheckedFolders() {
        val tempDir = Files.createTempDirectory("selective-restore-media-").toFile()
        try {
            val camera = File(tempDir, "DCIM/Camera").apply { mkdirs() }
            val wechat = File(tempDir, "Pictures/WeiXin").apply { mkdirs() }
            val img1 = File(camera, "IMG_1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            File(wechat, "wx_1.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }

            val selectedOnly = ExtendedArchiveContent.collectRestorableMediaFiles(
                mediaRootDir = tempDir,
                selectedFolders = setOf("DCIM/Camera")
            )
            assertEquals(listOf(img1.absolutePath), selectedOnly.map { it.absolutePath })

            val allFiles = ExtendedArchiveContent.collectRestorableMediaFiles(
                mediaRootDir = tempDir,
                selectedFolders = null
            )
            assertEquals(2, allFiles.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /**
     * 验证照片和视频恢复路径保留备份中的多级目录结构，防止图集文件夹丢失并将图片混入照片总览目录。
     *
     * @return 无返回值；断言失败时由 JUnit 标记测试失败。
     */
    @Test
    fun resolveBackupFolderRelativePath_preservesAlbumHierarchy() {
        assertEquals(
            "DCIM/Camera/",
            ExtendedArchiveContent.resolveBackupFolderRelativePath("DCIM/Camera", "Pictures")
        )
        assertEquals(
            "Pictures/",
            ExtendedArchiveContent.resolveBackupFolderRelativePath("", "Pictures")
        )
    }
}
