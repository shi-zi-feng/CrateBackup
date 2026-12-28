package io.cratebackup.app.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证 Root 外置存储路径白名单与安全边界，防止路径穿越、空字节或非法前缀进入特权脚本。
 */
class RootStoragePathResolverTest {

    /**
     * 验证扩展数据已暂存或媒体降级导出时，Root 共享目录仍使用 CLI 写入。
     * 防止仅按媒体来源选择进程，导致联系人等项目在归档阶段收到 EPERM。
     */
    @Test
    fun stagedExportUsesRootForSharedOutput() {
        val cli = File("libcratebackup_cli.so")
        val shared = RootStoragePathResolver.isRootManagedPath("/storage/emulated/0/Backups")
        assertSame(cli, BackupPipelineRepository.selectExtendedBackupCli(cli, shared, directMediaInput = false))
        assertSame(cli, BackupPipelineRepository.selectExtendedBackupCli(cli, shared, directMediaInput = true))
    }

    /**
     * 验证私有目录仅在媒体直读时需要 CLI，未获得 Root 工具时不凭空启动特权进程。
     * 防止普通模式或私有暂存误走 Root，或破坏原有相册直读能力。
     */
    @Test
    fun privateOutputPreservesMediaAndJniRoutes() {
        val cli = File("libcratebackup_cli.so")
        assertSame(cli, BackupPipelineRepository.selectExtendedBackupCli(cli, false, true))
        assertNull(BackupPipelineRepository.selectExtendedBackupCli(cli, false, false))
        assertNull(BackupPipelineRepository.selectExtendedBackupCli(null, true, false))
    }

    /** 验证仅修复旧版快照路径，防止私有路径或越界路径被误认作外置卷备份并触发提权。 */
    @Test
    fun legacySnapshotUsesMountPathWithoutBroadeningRootAccess() {
        val path = "/data/media/0/Backups/cdc_vault/snapshots/snap_1.json"
        assertEquals("/storage/emulated/0/Backups/cdc_vault/snapshots/snap_1.json",
            RootStoragePathResolver.catalogPath(path, true))
        assertEquals(path, RootStoragePathResolver.catalogPath(path, false))
        val unsafe = path.replace("Backups", "../private")
        assertEquals(unsafe, RootStoragePathResolver.catalogPath(unsafe, true))
    }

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
