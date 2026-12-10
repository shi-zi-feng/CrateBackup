package io.cratebackup.app.extended

import io.cratebackup.app.domain.ActiveBackupState
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.RestoreUiState
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ExtendedAnimationVisualProvider] 与相关领域模型扩展字段的纯 JVM 单元测试。
 *
 * 重点覆盖：全量扩展类型视觉规格完备性、默认设置值、隐私盒式模糊平滑效果、4×4 真实色阵提取、
 * 均匀抽帧下标、降采样比例计算、解包目录零落盘与安全降级行为。
 */
class ExtendedAnimationVisualProviderTest {

    /**
     * 验证全部 10 种 [ExtendedDataType]（含历史兼容项 `PHOTOS_VIDEOS`）均具备完整的视觉规格：
     * 非空中文徽标、4 个不透明高亮色、16 个不透明 4×4 像素色阵以及准确的媒体/视频标记。
     * 防止新增扩展类型后遗漏视觉配色导致舞台空白或越界崩溃。
     */
    @Test
    @Suppress("DEPRECATION")
    fun allExtendedDataTypesHaveCompleteOpaqueVisualSpecs() {
        val seenGrids = HashSet<List<Int>>()
        for (type in ExtendedDataType.entries) {
            val spec = ExtendedAnimationVisualProvider.visualSpec(type)
            assertEquals("视觉规格类型应与请求枚举一致", type, spec.type)
            assertTrue("类别徽标不可为空：${type.name}", spec.badgeLabel.isNotBlank())
            assertEquals("强调色板应包含 4 个颜色：${type.name}", 4, spec.accentColors.size)
            assertEquals("默认像素网格应为 4×4=16 格：${type.name}", 16, spec.defaultPixelGrid.size)

            spec.accentColors.forEach { argb ->
                assertEquals("强调色必须不透明：${type.name}", 0xFF, (argb ushr 24) and 0xFF)
            }
            spec.defaultPixelGrid.forEach { argb ->
                assertEquals("默认色阵像素必须不透明：${type.name}", 0xFF, (argb ushr 24) and 0xFF)
            }
            assertEquals("isMedia 标记应与领域枚举一致", type.isMediaType, spec.isMedia)
            assertEquals("仅 VIDEOS 应标记为视频类型", type == ExtendedDataType.VIDEOS, spec.isVideo)
            seenGrids.add(spec.defaultPixelGrid)
        }
        assertEquals("每种扩展数据类型都应拥有独立可区分的 4×4 默认色阵", ExtendedDataType.entries.size, seenGrids.size)
    }

    /**
     * 验证设置与舞台状态模型的默认契约：`showMediaThumbnailsInAnimation` 默认开启（`true`），
     * 打包与解包状态的 `extendedVisualFrames` 默认为空映射，且舞台唯一键格式符合 `"0:ext.<lowercase>"`。
     * 防止默认值变更导致现有调用方或开关初始态回归。
     */
    @Test
    fun domainModelDefaultsAndStageKeyContractHold() {
        val settings = BackupSettings()
        assertTrue("动画显示模糊照片缩略图默认应为开启", settings.showMediaThumbnailsInAnimation)
        assertTrue("打包状态视觉帧映射默认应为空", ActiveBackupState().extendedVisualFrames.isEmpty())
        assertTrue("解包状态视觉帧映射默认应为空", RestoreUiState().extendedVisualFrames.isEmpty())

        assertEquals("0:ext.photos", ExtendedAnimationVisualProvider.extendedStageKey(ExtendedDataType.PHOTOS))
        assertEquals("0:ext.videos", ExtendedAnimationVisualProvider.extendedStageKey(ExtendedDataType.VIDEOS))
        assertEquals("0:ext.contacts", ExtendedAnimationVisualProvider.extendedStageKey(ExtendedDataType.CONTACTS))
    }

    /**
     * 验证可分离多遍盒式隐私模糊算法能够显著平滑高对比度边界（保护人脸与文字隐私），
     * 同时保持纯色图像颜色不变、所有像素完全不透明，并在非法维度下安全降级不抛异常。
     * 防止模糊算法边界越界或隐私模糊失效。
     */
    @Test
    fun boxBlurSmoothsSharpEdgesPreservesSolidColorAndHandlesInvalidInput() {
        val size = 16
        // 1. 左半纯白、右半纯黑的锐利跳变图
        val splitPixels = IntArray(size * size) { idx ->
            val x = idx % size
            if (x < size / 2) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        }
        val blurred = ExtendedAnimationVisualProvider.boxBlurPixels(
            pixels = splitPixels,
            width = size,
            height = size,
            radius = 3,
            passes = 2
        )
        assertEquals(splitPixels.size, blurred.size)
        blurred.forEach { argb ->
            assertEquals("模糊输出像素必须不透明", 0xFF, (argb ushr 24) and 0xFF)
        }
        // 中缝附近像素（x=7 和 x=8）应被混合为中间灰，不再是 255/0 锐利边界
        val leftOfSeamR = (blurred[8 * size + 7] ushr 16) and 0xFF
        val rightOfSeamR = (blurred[8 * size + 8] ushr 16) and 0xFF
        assertTrue("中缝左侧应明显柔化变暗，实际 R=$leftOfSeamR", leftOfSeamR in 80..210)
        assertTrue("中缝右侧应明显柔化变亮，实际 R=$rightOfSeamR", rightOfSeamR in 45..180)
        assertTrue("中缝两侧跳变幅度应大幅缩小", abs(leftOfSeamR - rightOfSeamR) < 80)

        // 2. 纯色图像经模糊后颜色应保持一致
        val solidColor = 0xFF38BDF8.toInt()
        val solidPixels = IntArray(size * size) { solidColor }
        val blurredSolid = ExtendedAnimationVisualProvider.boxBlurPixels(solidPixels, size, size, radius = 3, passes = 2)
        assertTrue("纯色图模糊后应保持原色", blurredSolid.all { it == solidColor })

        // 3. 非法尺寸输入不抛异常
        val emptyOut = ExtendedAnimationVisualProvider.boxBlurPixels(IntArray(0), 0, 0)
        assertEquals(0, emptyOut.size)
    }

    /**
     * 验证从四象限分色像素数组提取的 4×4 色阵能准确反映四个区域的真实 RGB 主色且全部不透明。
     * 防止 4×4 色阵行列索引错位导致亚克力立方体颜色失真。
     */
    @Test
    fun extractPixelGridFromPixelsCapturesQuadrantColorsAccurately() {
        val size = 8
        val red = 0xFFFF0000.toInt()
        val green = 0xFF00FF00.toInt()
        val blue = 0xFF0000FF.toInt()
        val yellow = 0xFFFFFF00.toInt()

        val pixels = IntArray(size * size) { idx ->
            val x = idx % size
            val y = idx / size
            when {
                y < 4 && x < 4 -> red
                y < 4 && x >= 4 -> green
                y >= 4 && x < 4 -> blue
                else -> yellow
            }
        }

        val grid = ExtendedAnimationVisualProvider.extractPixelGridFromPixels(pixels, size, size, gridSize = 4)
        assertEquals(16, grid.size)
        // 左上象限 (0,0) -> 红；右上象限 (3,0) -> 绿；左下象限 (0,3) -> 蓝；右下象限 (3,3) -> 黄
        assertEquals(red, grid[0])
        assertEquals(green, grid[3])
        assertEquals(blue, grid[12])
        assertEquals(yellow, grid[15])
    }

    /**
     * 验证均匀抽帧下标算法与大图 `inSampleSize` 降采样计算满足边界条件。
     * 防止连拍抽帧重复下标或超大照片解码 OOM。
     */
    @Test
    fun spreadIndicesAndSampleSizeCoverEdgeCases() {
        assertEquals(emptyList<Int>(), ExtendedAnimationVisualProvider.pickSpreadIndices(0, 6))
        assertEquals(listOf(0, 1, 2), ExtendedAnimationVisualProvider.pickSpreadIndices(3, 6))
        assertEquals(listOf(0), ExtendedAnimationVisualProvider.pickSpreadIndices(20, 1))

        val spread = ExtendedAnimationVisualProvider.pickSpreadIndices(100, 6)
        assertEquals(6, spread.size)
        assertEquals(0, spread.first())
        assertEquals(99, spread.last())
        assertEquals("抽帧下标必须严格去重", spread.size, spread.distinct().size)

        assertEquals(1, ExtendedAnimationVisualProvider.calculateInSampleSize(100, 100, 144))
        assertEquals(16, ExtendedAnimationVisualProvider.calculateInSampleSize(4000, 3000, 144))
        assertEquals(1, ExtendedAnimationVisualProvider.calculateInSampleSize(0, -1, 144))
    }

    /**
     * 验证解包目录候选文件收集能按照片/视频扩展名精确过滤，跳过隐藏目录与空文件；
     * 并且当缩略图开关关闭、类型为非媒体、或目录不存在时，安全降级返回默认 4×4 色阵帧且**零文件落盘**。
     * 防止隐私开关关闭后仍访问媒体或产生磁盘缩略图缓存。
     */
    @Test
    fun extractedDirectoryScanningAndFallbackGuaranteeZeroDiskWrites() = withTempDirectory { root ->
        val photosDir = File(root, "extended/gallery/photos/DCIM/Camera").apply { mkdirs() }
        val videosDir = File(root, "extended/gallery/videos/Movies").apply { mkdirs() }
        val hiddenDir = File(root, "extended/gallery/photos/.thumbnails").apply { mkdirs() }

        File(photosDir, "img_01.jpg").writeText("fake-jpg-bytes", Charsets.UTF_8)
        File(photosDir, "img_02.png").writeText("fake-png-bytes", Charsets.UTF_8)
        File(photosDir, "empty.jpg").writeBytes(ByteArray(0))
        File(hiddenDir, "cached.jpg").writeText("hidden-thumb", Charsets.UTF_8)
        File(videosDir, "clip_01.mp4").writeText("fake-mp4-bytes", Charsets.UTF_8)
        File(videosDir, "manifest.json").writeText("{}", Charsets.UTF_8)

        val photoFiles = ExtendedAnimationVisualProvider.collectCandidateMediaFiles(root, ExtendedDataType.PHOTOS)
        assertEquals(listOf("img_01.jpg", "img_02.png"), photoFiles.map { it.name })

        val videoFiles = ExtendedAnimationVisualProvider.collectCandidateMediaFiles(root, ExtendedDataType.VIDEOS)
        assertEquals(listOf("clip_01.mp4"), videoFiles.map { it.name })

        val filesBefore = root.walkTopDown().filter { it.isFile }.map { it.absolutePath }.toSet()

        // 1. 开关关闭时直接返回默认降级帧（blurredBitmap == null）
        val disabledFrames = runBlocking {
            ExtendedAnimationVisualProvider.sampleExtractedDirectoryFrames(
                extractedDir = root,
                type = ExtendedDataType.PHOTOS,
                showThumbnails = false
            )
        }
        assertEquals(1, disabledFrames.size)
        assertNull("关闭开关时不得生成模糊位图", disabledFrames.first().blurredBitmap)
        assertEquals(ExtendedAnimationVisualProvider.defaultPixelGrid(ExtendedDataType.PHOTOS), disabledFrames.first().pixelGrid)

        // 2. 非媒体类型直接返回默认降级帧
        val contactFrames = runBlocking {
            ExtendedAnimationVisualProvider.sampleExtractedDirectoryFrames(
                extractedDir = root,
                type = ExtendedDataType.CONTACTS,
                showThumbnails = true
            )
        }
        assertEquals(1, contactFrames.size)
        assertNull(contactFrames.first().blurredBitmap)
        assertEquals(ExtendedAnimationVisualProvider.defaultPixelGrid(ExtendedDataType.CONTACTS), contactFrames.first().pixelGrid)

        // 3. 不存在的目录安全降级不抛异常
        val missingFrames = runBlocking {
            ExtendedAnimationVisualProvider.sampleExtractedDirectoryFrames(
                extractedDir = File(root, "does_not_exist"),
                type = ExtendedDataType.VIDEOS,
                showThumbnails = true
            )
        }
        assertEquals(1, missingFrames.size)
        assertTrue("视频降级帧仍应保留视频角标标记", missingFrames.first().isVideo)
        assertNull(missingFrames.first().blurredBitmap)

        // 4. 验证零落盘：整个过程未在目录中产生任何新文件
        val filesAfter = root.walkTopDown().filter { it.isFile }.map { it.absolutePath }.toSet()
        assertEquals("视觉采样与降级流程严禁写入任何磁盘文件", filesBefore, filesAfter)
    }

    /**
     * 验证历史 `PHOTOS_VIDEOS` 合并项使用的交错合并函数能均匀穿插两组元素并严格遵守上限。
     * 防止历史合并相册仅展示单一类型或超过最大帧数限制。
     */
    @Test
    fun interleaveListsAlternatesAndRespectsLimit() {
        val merged = ExtendedAnimationVisualProvider.interleaveLists(
            first = listOf("P1", "P2", "P3"),
            second = listOf("V1", "V2"),
            limit = 4
        )
        assertEquals(listOf("P1", "V1", "P2", "V2"), merged)
    }

    /**
     * 创建独立临时目录并在测试块结束后递归清理的辅助方法。
     *
     * @param block 接收临时根目录的测试逻辑块。
     */
    private fun withTempDirectory(block: (File) -> Unit) {
        val tempDir = Files.createTempDirectory("cratebackup-visual-test").toFile()
        try {
            block(tempDir)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
