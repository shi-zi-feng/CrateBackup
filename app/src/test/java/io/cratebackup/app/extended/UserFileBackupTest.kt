package io.cratebackup.app.extended

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 验证 [UserFileBackup] 对齐 Rust `validate_payload_dir` 的路径判定、载荷复制校验及目录安全替换逻辑。
 */
class UserFileBackupTest {
    /** 每个用例结束后自动清理的隔离临时目录。 */
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /** 测试用标准小写 UUID 来源标识。 */
    private val originId = "52e58c42-4808-47fe-9e85-1830f2cf0103"

    /**
     * 验证私有边界与后缀判定与 Rust `root_files.rs` 完全一致，区分零拷贝直通路径与需中转外部路径。
     *
     * 回归风险：外部 `getExternalFilesDir` 路径被误直传至 CLI 触发拒绝，或放行非法用户/包名/大写 UUID。
     */
    @Test
    fun isAllowedRootPayloadPath_matchesRustContract() {
        assertTrue(
            UserFileBackup.isAllowedRootPayloadPath(
                "/data/user/0/io.cratebackup.app/cache/cratebackup_work/extended/user_files/sources/$originId/data",
                userId = 0
            )
        )
        assertTrue(
            UserFileBackup.isAllowedRootPayloadPath(
                "/data/data/io.cratebackup.app/cache/x/extended/user_files/data",
                userId = 0
            )
        )
        assertTrue(
            UserFileBackup.isAllowedRootPayloadPath(
                "/data/user/10/io.cratebackup.app/cache/cratebackup_work/user-files-stage-1/extended/user_files/sources/$originId/data",
                userId = 10
            )
        )

        // 外部共享存储路径、跨用户、错误包名、大写 UUID、越界段与非法后缀均应判定为不可直传。
        assertFalse(
            UserFileBackup.isAllowedRootPayloadPath(
                "/storage/emulated/0/Android/data/io.cratebackup.app/files/CrateBackups/extended/user_files/sources/$originId/data",
                userId = 0
            )
        )
        assertFalse(
            UserFileBackup.isAllowedRootPayloadPath(
                "/data/data/io.cratebackup.app/cache/extended/user_files/data",
                userId = 10
            )
        )
        assertFalse(
            UserFileBackup.isAllowedRootPayloadPath(
                "/data/user/0/com.other.app/cache/extended/user_files/sources/$originId/data",
                userId = 0
            )
        )
        assertFalse(
            UserFileBackup.isAllowedRootPayloadPath(
                "/data/user/0/io.cratebackup.app/cache/extended/user_files/sources/${originId.uppercase()}/data",
                userId = 0
            )
        )
        assertFalse(
            UserFileBackup.isAllowedRootPayloadPath(
                "/data/user/0/io.cratebackup.app/cache/../cache/extended/user_files/data",
                userId = 0
            )
        )
        assertFalse(
            UserFileBackup.isAllowedRootPayloadPath(
                "/data/user/0/io.cratebackup.app/cache/other/data",
                userId = 0
            )
        )
        assertFalse(
            UserFileBackup.isAllowedRootPayloadPath(
                "data/user/0/io.cratebackup.app/cache/extended/user_files/data",
                userId = 0
            )
        )
    }

    /**
     * 验证 [UserFileBackup.copyEntriesVerified] 完整复制空目录与文件，并在字节数不符、符号链接或取消时快速失败。
     *
     * 回归风险：中转复制漏拷贝空目录或截断文件后仍继续执行特权备份/恢复。
     */
    @Test
    fun copyEntriesVerified_preservesStructureAndEnforcesIntegrity() {
        val src = temporaryFolder.newFolder("src")
        val dst = temporaryFolder.newFolder("dst")
        File(src, "文档/空目录").mkdirs()
        val payloadText = "校验内容-UTF8"
        val payloadBytes = payloadText.toByteArray(Charsets.UTF_8)
        File(src, "文档/说明.txt").writeBytes(payloadBytes)

        val entries = listOf(
            UserFileEntry("文档", "vnd.android.document/directory", 0),
            UserFileEntry("文档/空目录", "vnd.android.document/directory", 0),
            UserFileEntry("文档/说明.txt", "text/plain", payloadBytes.size.toLong())
        )
        UserFileBackup.copyEntriesVerified(src, dst, entries) { false }
        assertTrue(File(dst, "文档/空目录").isDirectory)
        assertEquals(payloadText, File(dst, "文档/说明.txt").readText(Charsets.UTF_8))

        val mismatchedEntries = listOf(
            UserFileEntry("文档", "vnd.android.document/directory", 0),
            UserFileEntry("文档/说明.txt", "text/plain", payloadBytes.size.toLong() + 1)
        )
        assertThrows(IllegalStateException::class.java) {
            UserFileBackup.copyEntriesVerified(src, temporaryFolder.newFolder("dst_bad"), mismatchedEntries) { false }
        }
        assertThrows(CancellationException::class.java) {
            UserFileBackup.copyEntriesVerified(src, temporaryFolder.newFolder("dst_cancel"), entries) { true }
        }

        val outside = temporaryFolder.newFile("outside.txt").apply { writeBytes(payloadBytes) }
        val symlinkSrc = temporaryFolder.newFolder("src_link")
        val symlinkSupported = runCatching {
            Files.createSymbolicLink(File(symlinkSrc, "link.txt").toPath(), outside.toPath())
            true
        }.getOrDefault(false)
        assumeTrue("当前环境不支持创建符号链接", symlinkSupported)
        assertThrows(IllegalStateException::class.java) {
            UserFileBackup.copyEntriesVerified(
                symlinkSrc,
                temporaryFolder.newFolder("dst_link"),
                listOf(UserFileEntry("link.txt", "text/plain", payloadBytes.size.toLong()))
            ) { false }
        }
    }

    /**
     * 验证 [UserFileBackup.replaceDirectorySafely] 能安全替换既有目录且不遗留备份副目录。
     *
     * 回归风险：替换既有外部载荷目录后遗留 `.bak-*` 目录或丢失新写入文件。
     */
    @Test
    fun replaceDirectorySafely_replacesExistingContentCleanly() {
        val parent = temporaryFolder.newFolder("swap")
        val target = File(parent, "data").apply { mkdirs() }
        File(target, "old.txt").writeText("旧内容", Charsets.UTF_8)
        val stage = File(parent, ".data.tmp-1").apply { mkdirs() }
        File(stage, "new.txt").writeText("新内容", Charsets.UTF_8)

        UserFileBackup.replaceDirectorySafely(stage, target)

        assertFalse(stage.exists())
        assertFalse(File(target, "old.txt").exists())
        assertEquals("新内容", File(target, "new.txt").readText(Charsets.UTF_8))
        assertEquals(listOf("data"), parent.list()?.toList())
    }
}
