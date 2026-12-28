package io.cratebackup.app.extended

import io.cratebackup.app.data.ShellCommandResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        assertTrue(restoreScript.contains("CE='/data/user/0/com.example.launcher'"))
        assertTrue(restoreScript.contains("WORK=\$BASE/.cb_launcher_stage_\$\$"))
        assertTrue(restoreScript.contains("mkdir -m 700 \"\$WORK\""))
        assertTrue(restoreScript.contains("STAGE=\$WORK/new"))
        assertTrue(restoreScript.contains("BAK=\$WORK/old"))
        assertFalse(restoreScript.contains("STAGE=\"'"))
        assertFalse(restoreScript.contains("BAK=\"'"))
        assertFalse(restoreScript.contains("rm -rf '/data/user/0/com.example.launcher'/databases"))
        assertFalse(restoreScript.contains("rm -rf \"\$target\""))
        assertTrue(restoreScript.contains("FOLDERS='databases shared_prefs'"))
        val verification = restoreScript.substringAfter("verify_area() {").substringBefore("rollback_folder() {")
        assertTrue(verification.contains("for folder in \$FOLDERS"))
        assertTrue(verification.contains("target=\$BASE/\$folder"))
        assertTrue(verification.contains("(find \"\$target\" -print0 | xargs -0 -n 32 restorecon -F 2>/dev/null || true)"))
        assertTrue(verification.contains("restorecon -F 2>/dev/null || exit 8"))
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
        assertTrue(script.contains("DE='/data/user_de/0/com.android.launcher'"))
        assertTrue(script.contains("if [ ! -d \"\$2/databases\" ] && [ ! -d \"\$2/shared_prefs\" ]; then return 0; fi"))
        assertTrue(script.contains("cp -RP \"\$from\" \"\$STAGE/\$folder\""))
        assertTrue(script.contains("diff -qr \"\$from\" \"\$STAGE/\$folder\""))
        assertTrue(script.contains("am force-stop --user 0 \"\$PKG\""))
        val commands = script.substringAfter("trap cleanup EXIT;").lines().map { it.trim() }
        val order = $$"""
            check_tree "$SRC"
            prepare_area "$CE" "$SRC"
            prepare_area "$DE" "$SRC/user_de"
            check_databases
            stop_launcher || exit 11
            publish_area "$CE" "$CE_ID"
            publish_area "$DE" "$DE_ID"
            launcher_idle || stop_launcher || exit 11
            verify_area "$CE" "$CE_ID" "$SRC"
            verify_area "$DE" "$DE_ID" "$SRC/user_de"
            launcher_idle || exit 11
            COMMITTED=1
        """.trimIndent().lines()
        assertEquals(order, commands.filter { it in order })
        assertTrue(script.endsWith("COMMITTED=1"))
    }

    /**
     * 验证主用户桌面打开的数据库与 CE、DE 归档分区对应，并处理 CE 别名和伴随文件。
     * 防止仅有偏好设置、仅有 WAL 或错误分区的旧归档被当作活跃布局。
     */
    @Test
    fun launcherRestoreChecksOpenDatabasesInTheirOwnArea() {
        val script = ExtendedDataBackupService.buildRestoreLauncherLayoutScript("com.android.launcher", "/stage")
        assertTrue(script.contains("[ \"\$uid\" -lt 100000 ]"))
        assertTrue(script.contains("\"\$PKG\"|\"\$PKG\":*"))
        assertTrue(script.contains("readlink /proc/\"\$pid\"/fd/*"))
        assertTrue(script.contains("\"\$CE/databases/\"*|\"/data/data/\$PKG/databases/\"*) archive=\"\$SRC/databases\""))
        assertTrue(script.contains("\"\$DE/databases/\"*) archive=\"\$SRC/user_de/databases\""))
        assertTrue(script.contains("*-wal|*-shm|*-journal"))
        assertTrue(script.contains("[ -s \"\$archive/\$name\" ] || exit 12"))
        assertTrue(script.contains("if [ \"\$CE_ACTIVE\" = 0 ]; then check_existing \"\$CE\" \"\$SRC\""))
        assertTrue(script.contains("if [ \"\$DE_ACTIVE\" = 0 ]; then check_existing \"\$DE\" \"\$SRC/user_de\""))
        assertTrue(script.contains("[ -n \"\$main\" ] || exit 12"))
    }

    /**
     * 验证发布后再次比较内容、回滚前先停桌面并核对新旧目录身份。
     * 防止桌面复活时同一目录被改写仍提交，或把别的进程重建的目录覆盖、嵌套或删除。
     */
    @Test
    fun launcherRestoreChecksPublishedContentAndPreservesUnownedDirectories() {
        val script = ExtendedDataBackupService.buildRestoreLauncherLayoutScript("com.android.launcher", "/stage")
        assertTrue(script.contains("launcher_idle && sleep 0.1 && launcher_idle"))
        assertTrue(script.contains("mv -nT \"\$STAGE/\$folder\" \"\$target\" || exit 7"))
        assertTrue(script.contains("missing \"\$STAGE/\$folder\" && same_dir \"\$target\" \"\$new\" || exit 7"))
        assertTrue(script.contains("diff -qr \"\$3/\$folder\" \"\$target\" >/dev/null 2>&1 || exit 13"))
        val rollback = script.substringAfter("rollback_folder() {").substringBefore("finish_area() {")
        assertTrue(rollback.contains("same_dir \"\$BAK/\$1\" \"\$old\" || return 1"))
        assertTrue(rollback.contains("same_dir \"\$target\" \"\$new\" || return 1"))
        assertTrue(rollback.contains("mv -nT \"\$BAK/\$1\" \"\$target\" || return 1"))
        val cleanup = script.substringAfter("cleanup() {").substringBefore("trap cleanup EXIT;")
        assertTrue(cleanup.indexOf("stop_launcher ||") in 0 until cleanup.indexOf("finish_area \"\$DE\""))
        assertTrue(cleanup.indexOf("exit 9") in 0 until cleanup.indexOf("exit 10"))
        assertTrue(cleanup.indexOf("exit 14") in 0 until cleanup.indexOf("@@LAUNCHER_RESTORED"))
    }

    /**
     * 验证完成标记只在正常退出时生效，回滚未确认、提交后清理失败和超时分别报告。
     * 防止 su 截断输出、普通日志含标记或清理异常时误报成功，且错误信息不包含原始日志。
     */
    @Test
    fun launcherRestoreRequiresCleanExitAndAnExactCompletionLine() {
        val ok = ShellCommandResult(0, "su\n@@LAUNCHER_RESTORED\n", "private-data")
        assertNull(ExtendedDataBackupService.launcherRestoreFailure(ok))
        for (output in listOf("", "prefix @@LAUNCHER_RESTORED", "@@LAUNCHER_RESTORED_partial")) {
            assertTrue(ExtendedDataBackupService.launcherRestoreFailure(ok.copy(stdout = output)) != null)
        }
        assertTrue(ExtendedDataBackupService.launcherRestoreFailure(ok.copy(timedOut = true))!!.contains("超时"))
        val messages = mapOf(9 to "回滚", 10 to "已替换", 11 to "进程", 12 to "数据库", 13 to "不一致", 14 to "清理")
        for ((code, reason) in messages) {
            val message = requireNotNull(ExtendedDataBackupService.launcherRestoreFailure(ok.copy(exitCode = code)))
            assertTrue(message.contains(reason))
            assertFalse(message.contains("private-data"))
        }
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
