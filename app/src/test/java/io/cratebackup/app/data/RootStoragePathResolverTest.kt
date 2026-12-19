package io.cratebackup.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证 Root 外置存储路径白名单与安全边界，防止路径穿越、空字节或非法前缀进入特权脚本。
 */
class RootStoragePathResolverTest {

    /**
     * 验证合法的外置存储绝对路径与可移动卷挂载路径被正常识别。
     *
     * 回归风险：合法 `/storage/` 或 `/mnt/media_rw/` 目录被误拒导致 Root 直写回退或误删索引。
     */
    @Test
    fun isRootManagedPath_acceptsValidStoragePaths() {
        assertTrue(RootStoragePathResolver.isRootManagedPath("/storage/emulated/0/CrateBackup"))
        assertTrue(RootStoragePathResolver.isRootManagedPath("/storage/ABCD-1234/Backups/a.cbak"))
        assertTrue(RootStoragePathResolver.isRootManagedPath("/mnt/media_rw/ABCD-1234/CrateBackup"))
    }

    /**
     * 验证包含 `..` 穿越段、空字节、反斜杠或非外置卷前缀的路径被严格拒绝。
     *
     * 回归风险：特权删除/拷贝脚本接收越界路径危及系统目录或应用私有数据。
     */
    @Test
    fun isRootManagedPath_rejectsTraversalAndUnsafePaths() {
        assertFalse(RootStoragePathResolver.isRootManagedPath("/storage/emulated/0/../../data/system/locksettings.db"))
        assertFalse(RootStoragePathResolver.isRootManagedPath("/storage/emulated/0/./CrateBackup"))
        assertFalse(RootStoragePathResolver.isRootManagedPath("/storage/"))
        assertFalse(RootStoragePathResolver.isRootManagedPath("/mnt/media_rw/"))
        assertFalse(RootStoragePathResolver.isRootManagedPath("/storage/emulated/0/bad\u0000path"))
        assertFalse(RootStoragePathResolver.isRootManagedPath("/storage\\emulated\\0\\CrateBackup"))
        assertFalse(RootStoragePathResolver.isRootManagedPath("/data/user/0/io.cratebackup.app/files"))
        assertFalse(RootStoragePathResolver.isRootManagedPath(""))
    }
}
