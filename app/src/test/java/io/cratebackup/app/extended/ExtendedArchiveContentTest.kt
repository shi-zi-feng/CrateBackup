package io.cratebackup.app.extended

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 验证 [ExtendedArchiveContent] 的速率计算、原子 UTF-8 清单写入与符号链接过滤契约。
 */
class ExtendedArchiveContentTest {
    /** 每个用例结束后自动清理的隔离临时目录。 */
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /**
     * 验证传输速率在大字节数（超过 9.22 GB）下不会发生 `Long` 乘法溢出，并在零或负输入下返回 `0L`。
     *
     * 回归风险：导出超 9.22 GB 视频目录时速率变为负数。
     */
    @Test
    fun computeTransferSpeedBytesPerSec_avoidsLongOverflow() {
        val twentyGb = 20_000_000_000L
        val tenSecondsNs = 10_000_000_000L
        assertEquals(2_000_000_000L, ExtendedArchiveContent.computeTransferSpeedBytesPerSec(twentyGb, tenSecondsNs))
        assertEquals(0L, ExtendedArchiveContent.computeTransferSpeedBytesPerSec(0L, tenSecondsNs))
        assertEquals(0L, ExtendedArchiveContent.computeTransferSpeedBytesPerSec(twentyGb, 0L))
        assertEquals(0L, ExtendedArchiveContent.computeTransferSpeedBytesPerSec(twentyGb, -100L))
    }

    /**
     * 验证原子 UTF-8 写入能安全创建与覆盖目标清单，且成功后不遗留 `.tmp` 临时文件。
     *
     * 回归风险：进程中断或重命名失败导致 `gallery_manifest.json` 被清空或残缺。
     */
    @Test
    fun writeTextAtomicallyUtf8_replacesContentWithoutLeftoverTempFile() {
        val dir = temporaryFolder.newFolder("manifest")
        val target = File(dir, "gallery_manifest.json")
        ExtendedArchiveContent.writeTextAtomicallyUtf8(target, """{"v":1,"label":"初版"}""")
        assertEquals("""{"v":1,"label":"初版"}""", target.readText(Charsets.UTF_8))
        assertFalse(File(dir, "gallery_manifest.json.tmp").exists())

        ExtendedArchiveContent.writeTextAtomicallyUtf8(target, """{"v":2,"label":"更新"}""")
        assertEquals("""{"v":2,"label":"更新"}""", target.readText(Charsets.UTF_8))
        assertFalse(File(dir, "gallery_manifest.json.tmp").exists())
    }

    /**
     * 验证恢复文件收集器跳过符号链接文件与符号链接目录，防止越界读取归档外文件。
     *
     * 回归风险：归档目录被注入符号链接时将外部敏感文件导入系统媒体库。
     */
    @Test
    fun collectRestorableMediaFiles_skipsSymbolicLinks() {
        val mediaRoot = temporaryFolder.newFolder("photos")
        val camera = File(mediaRoot, "DCIM/Camera").apply { mkdirs() }
        val valid = File(camera, "normal.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val outside = temporaryFolder.newFolder("outside")
        val secretFile = File(outside, "secret.jpg").apply { writeBytes(byteArrayOf(9, 9)) }

        val symlinkSupported = runCatching {
            Files.createSymbolicLink(File(camera, "link.jpg").toPath(), secretFile.toPath())
            Files.createSymbolicLink(File(mediaRoot, "linked_dir").toPath(), outside.toPath())
            true
        }.getOrDefault(false)
        assumeTrue("当前环境不支持创建符号链接", symlinkSupported)

        val collected = ExtendedArchiveContent.collectRestorableMediaFiles(mediaRoot, selectedFolders = null)
        assertEquals(listOf(valid.canonicalFile), collected.map { it.canonicalFile })
        assertTrue(collected.none { it.name == "link.jpg" || it.name == "secret.jpg" })
    }
}
