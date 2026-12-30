package io.cratebackup.app.extended

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证 [ExtendedDataBackupService] 特权 Shell 脚本的 POSIX 优先级分组、权限收敛、先暂存后替换及批量恢复判定。
 */
class ExtendedDataBackupServiceSecurityTest {

    /**
     * 验证 Wi-Fi 备份与恢复脚本均对可选命令使用子壳分组，并将备份文件权限收敛为 `600`。
     *
     * 回归风险：POSIX `&&`/`||` 左结合吞掉 `exit 2`/`cp -f`/`chmod` 错误，或将 Wi-Fi 凭据暴露为全局可读。
     */
    @Test
    fun wifiScriptsGroupOptionalCommandsAndProtectPermissions() {
        val backupScript = ExtendedDataBackupService.buildBackupWifiConfigScript(
            destPath = "/data/user/0/io.cratebackup.app/files/WifiConfigStore.xml",
            callerUid = 10240
        )
        assertTrue(backupScript.contains("(chown 10240:10240 "))
        assertTrue(backupScript.contains("|| true)"))
        assertTrue(backupScript.contains("chmod 600 "))
        assertTrue(backupScript.contains("restorecon -F "))
        assertFalse(backupScript.contains("chmod 644"))

        val restoreScript = ExtendedDataBackupService.buildRestoreWifiConfigScript(
            srcPath = "/data/user/0/io.cratebackup.app/files/WifiConfigStore.xml"
        )
        assertTrue(restoreScript.contains("(chown system:system \"\$DST\" 2>/dev/null || true)"))
        assertTrue(restoreScript.contains("chmod 600 \"\$DST\""))
        assertTrue(restoreScript.contains("(restorecon \"\$DST\" 2>/dev/null || true)"))
    }

    /**
     * 验证桌面布局备份脚本收敛权限为 `u+rwX,go-rwx`，恢复脚本先暂存并配置 `EXIT` 回滚，且标签扫描限制每批路径数。
     *
     * 回归风险：复制失败前 `rm -rf` 永久抹除桌面数据、未分组 `|| true` 假成功、参数过长或单引号路径落入双引号导致路径字面量错误。
     */
    @Test
    fun launcherScriptsStageBeforeSwapAndAvoidUnquotedPrecedenceBugs() {
        val backupScript = ExtendedDataBackupService.buildBackupLauncherLayoutScript(
            launcherPkg = "com.example.launcher",
            stageDirPath = "/data/user/0/io.cratebackup.app/files/.launcher.stage",
            callerUid = 10240
        )
        assertTrue(backupScript.contains("(chown -R 10240:10240 "))
        assertTrue(backupScript.contains("chmod -R u+rwX,go-rwx "))
        assertFalse(backupScript.contains("a+rX"))

        val restoreScript = ExtendedDataBackupService.buildRestoreLauncherLayoutScript(
            launcherPkg = "com.example.launcher",
            srcDirPath = "/data/user/0/io.cratebackup.app/files/com.example.launcher"
        )
        assertTrue(restoreScript.contains("set -e;"))
        assertTrue(restoreScript.contains("trap cleanup EXIT;"))
        assertTrue(restoreScript.contains("STAGE='/data/user/0/com.example.launcher'/.cb_launcher_stage_\$\$;"))
        assertTrue(restoreScript.contains("BAK='/data/user/0/com.example.launcher'/.cb_launcher_bak_\$\$;"))
        assertFalse(restoreScript.contains("STAGE=\"'"))
        assertFalse(restoreScript.contains("BAK=\"'"))
        assertFalse(restoreScript.contains("rm -rf '/data/user/0/com.example.launcher'/databases"))
        assertTrue(restoreScript.contains("(find '/data/user/0/com.example.launcher'/databases -print0 | xargs -0 -n 32 restorecon -F 2>/dev/null || true)"))
        assertTrue(restoreScript.contains("(find '/data/user/0/com.example.launcher'/shared_prefs -print0 | xargs -0 -n 32 restorecon -F 2>/dev/null || true)"))
    }

    /**
     * 验证 ColorOS 将桌面放在 DE 时仍能预估及导出，且双区同名文件与旧版 CE 归档互不冲突。
     * 防止遗漏数据库伴随文件、复制时数据变化仍提交或误将两个区域合并。
     */
    @Test
    fun launcherEstimateAndBackupKeepBothStorageAreasSeparate() {
        val pkg = "com.android.launcher"
        val estimate = ExtendedDataBackupService.buildEstimateLauncherLayoutScript(pkg)
        val backup = ExtendedDataBackupService.buildBackupLauncherLayoutScript(pkg, "/stage", 10240)
        for (folder in listOf("databases", "shared_prefs")) {
            val ce = "'/data/user/0/$pkg'/$folder"
            val de = "'/data/user_de/0/$pkg'/$folder"
            assertTrue(estimate.contains(ce))
            assertTrue(estimate.contains(de))
            assertTrue(backup.contains("cp -RP $ce '/stage'/$folder"))
            assertTrue(backup.contains("cp -RP $de '/stage'/user_de/$folder"))
        }
        assertTrue(backup.contains("diff -qr '/data/user_de/0/$pkg'/databases"))
        assertTrue(backup.contains("|| exit 7"))
        assertTrue(backup.contains("find '/stage' -print0 | xargs -0 -n 32 restorecon -F"))
        assertFalse(backup.contains("force-stop"))
    }

    /**
     * 验证恢复只替换归档实际包含的区域，双区都暂存完毕后才操作桌面，避免 DE 复制失败破坏 CE。
     * 旧版归档没有 user_de 子目录时不得覆盖设备上的 DE 数据。
     */
    @Test
    fun launcherRestoreStagesBothAreasBeforeSwitching() {
        val script = ExtendedDataBackupService.buildRestoreLauncherLayoutScript("com.android.launcher", "/stage")
        val stop = script.indexOf("am force-stop --user 0")
        val firstSwap = script.indexOf("mv \"\$STAGE/databases\"")
        assertTrue(stop > 0 && firstSwap > stop)
        for (suffix in listOf("", "/user_de")) {
            val source = "'/stage'$suffix"
            assertTrue(script.contains("if [ -d $source/databases ] || [ -d $source/shared_prefs ]"))
            assertTrue(script.indexOf("cp -RP $source/shared_prefs") in 0 until stop)
        }
        assertTrue(script.contains("STAGE='/data/user_de/0/com.android.launcher'/.cb_launcher_stage_\$\$"))
        assertTrue(script.contains("mv \"\$BAK/databases\" '/data/user_de/0/com.android.launcher'/databases"))
        assertTrue(script.endsWith("COMMITTED=1"))
    }

    /**
     * 验证联系人/通话记录批量恢复在空备份时允许成功，而在存在记录但全部写入失败时返回 `false`。
     *
     * 回归风险：权限受限或 Provider 拒绝写入时 0/N 仍误报恢复成功。
     */
    @Test
    fun isBatchRestoreSuccessful_failsWhenAllRowsFail() {
        assertTrue(ExtendedDataBackupService.isBatchRestoreSuccessful(totalRows = 0, restoredRows = 0))
        assertFalse(ExtendedDataBackupService.isBatchRestoreSuccessful(totalRows = 5, restoredRows = 0))
        assertTrue(ExtendedDataBackupService.isBatchRestoreSuccessful(totalRows = 5, restoredRows = 1))
        assertTrue(ExtendedDataBackupService.isBatchRestoreSuccessful(totalRows = 5, restoredRows = 5))
    }

}
