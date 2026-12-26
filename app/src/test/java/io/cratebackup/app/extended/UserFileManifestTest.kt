package io.cratebackup.app.extended

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 检查文件清单保存目录层级以及恢复前拒绝无效路径的行为。 */
class UserFileManifestTest {
    /** 为各套归档样本提供测试结束后自动清理的独立目录。 */
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /** 用于模拟本地已记录原目录的固定标识。 */
    private val origin = "52e58c42-4808-47fe-9e85-1830f2cf0103"

    /** 验证空目录、同名文件和中文名经过清单往返后仍能按原目录定位。 */
    @Test
    fun preservesEmptyFoldersAndOriginalNames() {
        val manifest = UserFileManifest(origin, listOf(
            UserFileEntry("项目", "vnd.android.document/directory", 0),
            UserFileEntry("项目/空文件夹", "vnd.android.document/directory", 0),
            UserFileEntry("项目/清单.txt", "text/plain", 24),
            UserFileEntry("清单.txt", "text/plain", 0)
        ))
        assertEquals(manifest, UserFileManifest.decode(manifest.encode()))
    }

    /** 验证损坏清单中的越界、重名与缺失父目录在写入目标之前被拒绝。 */
    @Test
    fun rejectsUnsafeOrAmbiguousPaths() {
        val file = UserFileEntry("正常.txt", "text/plain", 1)
        val badEntries = listOf(
            listOf(file.copy(path = "../目录")),
            listOf(file.copy(path = "/目录")),
            listOf(file.copy(path = "目录\\文件.txt")),
            listOf(file.copy(path = "未记录目录/正常.txt")),
            listOf(file, file),
            listOf(file, file.copy(path = "正常.txt/子项"))
        )
        badEntries.forEach { entries ->
            assertThrows(IllegalArgumentException::class.java) {
                UserFileManifest.decode(UserFileManifest(origin, entries).encode())
            }
        }
    }

    /** 验证两个来源的同名文件分开读取，防止恢复时混用另一个来源的载荷。 */
    @Test
    fun keepsSameNamedFilesFromDifferentSources() {
        val bundle = temporaryFolder.newFolder("multiple")
        val first = UserFileManifest(origin, listOf(UserFileEntry("清单.txt", "text/plain", 3)), "工作")
        val second = first.copy(originId = "800a6109-b38f-4d70-8ae2-ff3beabf528f", sourceName = "私人")
        createSource(File(bundle, "sources/${first.originId}"), first, "一")
        createSource(File(bundle, "sources/${second.originId}"), second, "二")

        assertEquals(
            mapOf(first to "一", second to "二"),
            UserFileManifest.readFromBundle(bundle) {}.associate { (manifest, payload) ->
                manifest to File(payload, "清单.txt").readText(Charsets.UTF_8)
            }
        )
    }

    /** 验证本机上一版生成的单目录布局仍能读取，防止升级后丢失历史归档的恢复入口。 */
    @Test
    fun readsPreviousSingleSourceLayout() {
        val bundle = temporaryFolder.newFolder("legacy")
        val manifest = UserFileManifest(origin, listOf(UserFileEntry("清单.txt", "text/plain", 3)))
        createSource(bundle, manifest, "旧")
        // 模拟旧版清单中没有来源名称字段的情况。
        val path = File(bundle, "manifest.json")
        val oldJson = org.json.JSONObject(path.readText(Charsets.UTF_8))
        oldJson.remove("sourceName")
        path.writeText(oldJson.toString(), Charsets.UTF_8)

        val (restored, payload) = UserFileManifest.readFromBundle(bundle) {}.single()
        assertEquals(manifest, restored)
        assertEquals("旧", File(payload, "清单.txt").readText(Charsets.UTF_8))
    }

    /**
     * 验证载荷目录中的文件符号链接或父目录符号链接在恢复前被拒绝，防止越界读取归档外文件。
     */
    @Test
    fun rejectsSymlinkEntriesInsideBundleData() {
        val outside = temporaryFolder.newFile("secret.txt").apply { writeText("机密", Charsets.UTF_8) }
        val outsideDir = temporaryFolder.newFolder("outside_dir").also {
            File(it, "nested.txt").writeText("机密", Charsets.UTF_8)
        }
        val bundleFileLink = temporaryFolder.newFolder("bundle_file_link")
        val dataFileLink = File(bundleFileLink, "data").apply { mkdirs() }
        val linkedFile = File(dataFileLink, "link.txt").toPath()
        val symlinkSupported = runCatching {
            Files.createSymbolicLink(linkedFile, outside.toPath())
            true
        }.getOrDefault(false)
        assumeTrue("当前环境不支持创建符号链接", symlinkSupported)

        val fileLinkManifest = UserFileManifest(origin, listOf(UserFileEntry("link.txt", "text/plain", outside.length())))
        File(bundleFileLink, "manifest.json").writeText(fileLinkManifest.encode(), Charsets.UTF_8)
        assertThrows(IllegalArgumentException::class.java) {
            UserFileManifest.readFromBundle(bundleFileLink) {}
        }

        val bundleDirLink = temporaryFolder.newFolder("bundle_dir_link")
        val dataDirLink = File(bundleDirLink, "data").apply { mkdirs() }
        Files.createSymbolicLink(File(dataDirLink, "sub").toPath(), outsideDir.toPath())
        val dirLinkManifest = UserFileManifest(
            origin,
            listOf(
                UserFileEntry("sub", "vnd.android.document/directory", 0),
                UserFileEntry("sub/nested.txt", "text/plain", File(outsideDir, "nested.txt").length())
            )
        )
        File(bundleDirLink, "manifest.json").writeText(dirLinkManifest.encode(), Charsets.UTF_8)
        assertThrows(IllegalArgumentException::class.java) {
            UserFileManifest.readFromBundle(bundleDirLink) {}
        }
    }

    /**
     * 在隔离目录构造与归档引擎解包结构一致的 UTF-8 样本。
     *
     * @param source 单来源的解包根目录。
     * @param manifest 该来源的文件清单。
     * @param text 样本文件内容。
     */
    private fun createSource(source: File, manifest: UserFileManifest, text: String) {
        val payload = File(source, "data").apply { mkdirs() }
        File(source, "manifest.json").writeText(manifest.encode(), Charsets.UTF_8)
        File(payload, "清单.txt").writeText(text, Charsets.UTF_8)
    }
}
