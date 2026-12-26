package io.cratebackup.app.extended

import io.cratebackup.app.domain.MediaFolderBucket
import io.cratebackup.app.domain.MediaKind
import io.cratebackup.app.domain.MediaScanEngine
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 双引擎相册文件夹扫描器（[MediaFolderScanner]）单元测试。
 *
 * 重点覆盖 Rust 原生目录统计通道、Android MediaStore 分组查询通道、
 * 权限/原生库缺失自动降档、Android 14+ 部分授权强制走 MediaStore、
 * 以及 AUTO 模式基于实测耗时的自动择优逻辑。
 */
class MediaFolderScannerTest {

    /**
     * 验证 Rust 原生扫描通道能够准确拆分同一目录（如 `DCIM/Camera`）中的照片与视频，
     * 遵守 `.nomedia` 排除规则，并对纯净单类目录调用 Rust 统计桥接校验字节数。
     *
     * 回归风险：混合目录将视频误计入照片体积，或未跳过 `.nomedia` 目录导致缓存图污染相册列表。
     */
    @Test
    fun rustChannelSeparatesPhotosAndVideosAndRespectsNomedia() = withTempDir { root ->
        val cameraDir = File(root, "DCIM/Camera").apply { mkdirs() }
        File(cameraDir, "IMG_001.jpg").writeBytes(ByteArray(4096))
        File(cameraDir, "IMG_002.heic").writeBytes(ByteArray(2048))
        File(cameraDir, "VID_001.mp4").writeBytes(ByteArray(16384))

        val screenshotsDir = File(root, "Pictures/Screenshots").apply { mkdirs() }
        File(screenshotsDir, "shot_1.png").writeBytes(ByteArray(1024))
        File(screenshotsDir, "shot_2.webp").writeBytes(ByteArray(3072))

        val hiddenDir = File(root, "Pictures/AppCache").apply { mkdirs() }
        File(hiddenDir, ".nomedia").writeText("", Charsets.UTF_8)
        File(hiddenDir, "cache.jpg").writeBytes(ByteArray(9999))

        val rustCalledKeys = ArrayList<String>()
        val fakeRust = object : RustDirectoryStatBridge {
            override val isAvailable: Boolean = true
            override fun measureDirectoriesBytes(folderPathsByKey: Map<String, List<String>>): Map<String, Long> {
                rustCalledKeys.addAll(folderPathsByKey.keys)
                return folderPathsByKey.mapValues { (_, paths) ->
                    paths.sumOf { p ->
                        File(p).listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
                    }
                }
            }
        }

        val scanner = MediaFolderScanner(
            environment = FakeScanEnvironment(
                hasPhotoPerm = true,
                hasVideoPerm = true,
                canDirectRead = true,
                storageRoot = root
            ),
            mediaStoreQuery = FakeMediaStoreQuery(emptyMap()),
            rustBridge = fakeRust
        )

        val photoResult = runBlocking {
            scanner.scanFolders(
                kind = MediaKind.PHOTOS,
                preference = MediaScanEnginePreference.PREFER_RUST,
                candidateRootOverride = root
            )
        }
        assertEquals(MediaScanEngine.RUST_NATIVE, photoResult.engineUsed)
        assertEquals(2, photoResult.folders.size)
        assertEquals(4, photoResult.totalFileCount)
        assertEquals(4096L + 2048L + 1024L + 3072L, photoResult.totalSizeBytes)
        // 纯净照片目录 Pictures/Screenshots 应触发 Rust 批量字节校验
        assertTrue("纯净单类目录应调用 Rust 统计桥接", "Pictures/Screenshots" in rustCalledKeys)

        val videoResult = runBlocking {
            scanner.scanFolders(
                kind = MediaKind.VIDEOS,
                preference = MediaScanEnginePreference.PREFER_RUST,
                candidateRootOverride = root
            )
        }
        assertEquals(MediaScanEngine.RUST_NATIVE, videoResult.engineUsed)
        assertEquals(1, videoResult.folders.size)
        assertEquals("DCIM/Camera", videoResult.folders.first().relativePath)
        assertEquals(1, videoResult.totalFileCount)
        assertEquals(16384L, videoResult.totalSizeBytes)
    }

    /**
     * 验证当 Rust 原生动态库未加载时，扫描器无缝自动降档至 MediaStore 并记录降档原因。
     *
     * 回归风险：无 JNI 动态库环境（或特定 ABI 缺失）下直接抛出 `UnsatisfiedLinkError` 崩溃。
     */
    @Test
    fun fallsBackToMediaStoreWhenRustNativeUnavailable() = withTempDir { root ->
        val expectedBuckets = listOf(
            MediaFolderBucket("DCIM/Camera", "Camera", "DCIM/Camera", MediaKind.PHOTOS, 12, 24_000L)
        )
        val scanner = MediaFolderScanner(
            environment = FakeScanEnvironment(
                hasPhotoPerm = true,
                hasVideoPerm = true,
                canDirectRead = true,
                storageRoot = root
            ),
            mediaStoreQuery = FakeMediaStoreQuery(mapOf(MediaKind.PHOTOS to expectedBuckets)),
            rustBridge = object : RustDirectoryStatBridge {
                override val isAvailable: Boolean = false
                override fun measureDirectoriesBytes(folderPathsByKey: Map<String, List<String>>): Map<String, Long>? = null
            }
        )

        val result = runBlocking { scanner.scanFolders(MediaKind.PHOTOS) }
        assertEquals(MediaScanEngine.AUTO_FALLBACK_MEDIA_STORE, result.engineUsed)
        assertEquals(1, result.folders.size)
        assertEquals(24_000L, result.totalSizeBytes)
        assertNotNull("降档时必须记录可读降档原因", result.fallbackReason)
        assertTrue(result.fallbackReason!!.contains("Rust"))
    }

    /**
     * 验证当 Android 14+ 处于部分相册授权模式（`READ_MEDIA_VISUAL_USER_SELECTED`）时，
     * 即便 Rust 与直读条件可用，也必须强制降档走 MediaStore 以严格遵守用户选定的授权范围。
     *
     * 回归风险：部分授权模式下误用文件系统直读导致越权扫描未授权照片。
     */
    @Test
    fun enforcesMediaStoreUnderAndroid14PartialVisualPermission() = withTempDir { root ->
        val cameraDir = File(root, "DCIM/Camera").apply { mkdirs() }
        File(cameraDir, "unselected.jpg").writeBytes(ByteArray(8192))

        val partialBuckets = listOf(
            MediaFolderBucket("DCIM/Camera", "Camera", "DCIM/Camera", MediaKind.PHOTOS, 1, 1024L)
        )
        val scanner = MediaFolderScanner(
            environment = FakeScanEnvironment(
                hasPhotoPerm = true,
                hasVideoPerm = true,
                partialPhotoOnly = true,
                canDirectRead = true,
                storageRoot = root
            ),
            mediaStoreQuery = FakeMediaStoreQuery(mapOf(MediaKind.PHOTOS to partialBuckets)),
            rustBridge = object : RustDirectoryStatBridge {
                override val isAvailable: Boolean = true
                override fun measureDirectoriesBytes(folderPathsByKey: Map<String, List<String>>): Map<String, Long>? = emptyMap()
            }
        )

        val result = runBlocking { scanner.scanFolders(MediaKind.PHOTOS, candidateRootOverride = root) }
        assertEquals(MediaScanEngine.AUTO_FALLBACK_MEDIA_STORE, result.engineUsed)
        assertEquals(1, result.totalFileCount)
        assertEquals(1024L, result.totalSizeBytes)
        assertTrue(result.fallbackReason.orEmpty().contains("部分相册授权"))
    }

    /**
     * 验证 AUTO 模式在双引擎均可用时自动对比耗时并选中更快的引擎，同时输出双通道实测耗时指标。
     *
     * 回归风险：双通道对比逻辑反向选择慢引擎，或未记录对比耗时导致无法评估性能收益。
     */
    @Test
    fun autoPreferenceSelectsFasterEngineAndRecordsBothTimings() = withTempDir { root ->
        val cameraDir = File(root, "DCIM/Camera").apply { mkdirs() }
        File(cameraDir, "a.jpg").writeBytes(ByteArray(2048))

        val mediaStoreBuckets = listOf(
            MediaFolderBucket("DCIM/Camera", "Camera", "DCIM/Camera", MediaKind.PHOTOS, 1, 2048L)
        )

        // 场景 A：模拟 Rust 耗时 10ms < MediaStore 耗时 45ms -> 应自动选择 RUST_NATIVE
        val clockA = AtomicLong(0L)
        val rustFastBridge = object : RustDirectoryStatBridge {
            override val isAvailable: Boolean = true
            override fun measureDirectoriesBytes(folderPathsByKey: Map<String, List<String>>): Map<String, Long> {
                clockA.addAndGet(10_000_000L) // +10ms
                return mapOf("DCIM/Camera" to 2048L)
            }
        }
        val slowMediaStore = object : MediaStoreFolderQuery {
            override fun queryFolders(kind: MediaKind): List<MediaFolderBucket> {
                clockA.addAndGet(45_000_000L) // +45ms
                return mediaStoreBuckets
            }
        }

        val scannerA = MediaFolderScanner(
            environment = FakeScanEnvironment(
                hasPhotoPerm = true,
                hasVideoPerm = true,
                canDirectRead = true,
                storageRoot = root
            ),
            mediaStoreQuery = slowMediaStore,
            rustBridge = rustFastBridge,
            clockNanos = { clockA.get() }
        )

        val resA = runBlocking {
            scannerA.scanFolders(MediaKind.PHOTOS, MediaScanEnginePreference.AUTO, candidateRootOverride = root)
        }
        assertEquals(MediaScanEngine.RUST_NATIVE, resA.engineUsed)
        assertEquals(10L, resA.rustElapsedMs)
        assertEquals(45L, resA.mediaStoreElapsedMs)
        assertNull(resA.fallbackReason)

        // 场景 B：模拟 Rust 耗时 60ms > MediaStore 耗时 15ms -> 应自动选择 MEDIA_STORE
        val clockB = AtomicLong(0L)
        val slowRustBridge = object : RustDirectoryStatBridge {
            override val isAvailable: Boolean = true
            override fun measureDirectoriesBytes(folderPathsByKey: Map<String, List<String>>): Map<String, Long> {
                clockB.addAndGet(60_000_000L) // +60ms
                return mapOf("DCIM/Camera" to 2048L)
            }
        }
        val fastMediaStore = object : MediaStoreFolderQuery {
            override fun queryFolders(kind: MediaKind): List<MediaFolderBucket> {
                clockB.addAndGet(15_000_000L) // +15ms
                return mediaStoreBuckets
            }
        }

        val scannerB = MediaFolderScanner(
            environment = FakeScanEnvironment(
                hasPhotoPerm = true,
                hasVideoPerm = true,
                canDirectRead = true,
                storageRoot = root
            ),
            mediaStoreQuery = fastMediaStore,
            rustBridge = slowRustBridge,
            clockNanos = { clockB.get() }
        )

        val resB = runBlocking {
            scannerB.scanFolders(MediaKind.PHOTOS, MediaScanEnginePreference.AUTO, candidateRootOverride = root)
        }
        assertEquals(MediaScanEngine.MEDIA_STORE, resB.engineUsed)
        assertEquals(60L, resB.rustElapsedMs)
        assertEquals(15L, resB.mediaStoreElapsedMs)

        // 同步验证 benchmarkEngines 输出完整双引擎对比报告
        val report = runBlocking { scannerB.benchmarkEngines(MediaKind.PHOTOS, candidateRootOverride = root) }
        assertEquals(MediaScanEngine.MEDIA_STORE, report.recommendedEngine)
        assertTrue(report.summary.contains("Rust="))
        assertTrue(report.summary.contains("MediaStore="))
    }

    /**
     * 验证扫描路径在 `PREFER_RUST`、`AUTO` 与 `benchmarkEngines` 下均不会吞掉 [CancellationException]。
     *
     * 回归风险：`runCatching` 捕获取消异常后误触发降档或返回空结果，导致协程取消失效。
     */
    @Test
    fun scanPathsPropagateCancellationException() = withTempDir { root ->
        val cameraDir = File(root, "DCIM/Camera").apply { mkdirs() }
        File(cameraDir, "a.jpg").writeBytes(ByteArray(128))

        val cancellingRust = object : RustDirectoryStatBridge {
            override val isAvailable: Boolean = true
            override fun measureDirectoriesBytes(folderPathsByKey: Map<String, List<String>>): Map<String, Long> {
                throw CancellationException("模拟取消 Rust")
            }
        }
        val scannerRust = MediaFolderScanner(
            environment = FakeScanEnvironment(
                hasPhotoPerm = true,
                hasVideoPerm = true,
                canDirectRead = true,
                storageRoot = root
            ),
            mediaStoreQuery = FakeMediaStoreQuery(emptyMap()),
            rustBridge = cancellingRust
        )

        assertThrows(CancellationException::class.java) {
            runBlocking {
                scannerRust.scanFolders(MediaKind.PHOTOS, MediaScanEnginePreference.PREFER_RUST, root)
            }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                scannerRust.scanFolders(MediaKind.PHOTOS, MediaScanEnginePreference.AUTO, root)
            }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                scannerRust.benchmarkEngines(MediaKind.PHOTOS, root)
            }
        }

        val cancellingMediaStore = object : MediaStoreFolderQuery {
            override fun queryFolders(kind: MediaKind): List<MediaFolderBucket> {
                throw CancellationException("模拟取消 MediaStore")
            }
        }
        val scannerMs = MediaFolderScanner(
            environment = FakeScanEnvironment(
                hasPhotoPerm = true,
                hasVideoPerm = true,
                canDirectRead = true,
                storageRoot = root
            ),
            mediaStoreQuery = cancellingMediaStore,
            rustBridge = object : RustDirectoryStatBridge {
                override val isAvailable: Boolean = true
                override fun measureDirectoriesBytes(folderPathsByKey: Map<String, List<String>>): Map<String, Long> =
                    mapOf("DCIM/Camera" to 128L)
            }
        )
        assertThrows(CancellationException::class.java) {
            runBlocking {
                scannerMs.scanFolders(MediaKind.PHOTOS, MediaScanEnginePreference.AUTO, root)
            }
        }
    }

    /**
     * 验证 Rust 原生扫描通道跳过符号链接目录，防止循环链接或统计外部存储以外的图片。
     *
     * 回归风险：仅依赖 `canonicalPath` 去重时仍会跟踪指向存储根目录外的符号链接目录。
     */
    @Test
    fun rustChannelSkipsSymlinkDirectories() = withTempDir { root ->
        val outside = Files.createTempDirectory("media-outside-").toFile()
        try {
            File(outside, "external.jpg").writeBytes(ByteArray(4096))
            val realDir = File(root, "DCIM/Camera").apply { mkdirs() }
            File(realDir, "inside.jpg").writeBytes(ByteArray(512))
            val symlinkCreated = runCatching {
                Files.createSymbolicLink(File(root, "DCIM/ExternalLink").toPath(), outside.toPath())
                true
            }.getOrDefault(false)
            assumeTrue("当前环境不支持创建符号链接", symlinkCreated)

            val scanner = MediaFolderScanner(
                environment = FakeScanEnvironment(
                    hasPhotoPerm = true,
                    hasVideoPerm = true,
                    canDirectRead = true,
                    storageRoot = root
                ),
                mediaStoreQuery = FakeMediaStoreQuery(emptyMap()),
                rustBridge = object : RustDirectoryStatBridge {
                    override val isAvailable: Boolean = true
                    override fun measureDirectoriesBytes(folderPathsByKey: Map<String, List<String>>): Map<String, Long>? = null
                }
            )
            val result = runBlocking {
                scanner.scanFolders(MediaKind.PHOTOS, MediaScanEnginePreference.PREFER_RUST, root)
            }
            assertEquals(1, result.folders.size)
            assertEquals("DCIM/Camera", result.folders.single().relativePath)
            assertEquals(1, result.totalFileCount)
            assertEquals(512L, result.totalSizeBytes)
        } finally {
            outside.deleteRecursively()
        }
    }

    /**
     * 测试用运行环境替身。
     */
    private class FakeScanEnvironment(
        private val hasPhotoPerm: Boolean,
        private val hasVideoPerm: Boolean,
        private val partialPhotoOnly: Boolean = false,
        private val partialVideoOnly: Boolean = false,
        private val canDirectRead: Boolean = false,
        private val storageRoot: File? = null
    ) : MediaScanEnvironment {
        override fun hasMediaStoreReadPermission(kind: MediaKind): Boolean = when (kind) {
            MediaKind.PHOTOS -> hasPhotoPerm
            MediaKind.VIDEOS -> hasVideoPerm
        }

        override fun isPartialVisualPermissionOnly(kind: MediaKind): Boolean = when (kind) {
            MediaKind.PHOTOS -> partialPhotoOnly
            MediaKind.VIDEOS -> partialVideoOnly
        }

        override fun canDirectReadExternalStorage(): Boolean = canDirectRead

        override fun externalStorageRoot(): File? = storageRoot
    }

    /**
     * 测试用 MediaStore 查询替身。
     */
    private class FakeMediaStoreQuery(
        private val data: Map<MediaKind, List<MediaFolderBucket>>
    ) : MediaStoreFolderQuery {
        override fun queryFolders(kind: MediaKind): List<MediaFolderBucket> = data[kind].orEmpty()
    }

    /**
     * 创建临时测试目录并在用例结束后递归清理。
     *
     * @param block 测试执行体。
     */
    private inline fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("media-folder-scanner-test-").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
