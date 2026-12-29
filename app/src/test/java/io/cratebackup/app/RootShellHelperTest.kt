package io.cratebackup.app

import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.BackupSettings
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [RootShellHelper] 安全参数转义、多用户解析、运行时权限/SSAID 解析与脚本构造单元测试。
 *
 * 验证特权命令拼装不会引入路径注入漏洞，多用户分身解析准确，ABX 二进制 SSAID 安全跳过，
 * 且单 APK、Split APK 与 CE/DE 私有数据恢复脚本严格符合多用户登录态保留契约。
 */
class RootShellHelperTest {

    /**
     * JUnit 临时目录规则，用于生成模拟 APK 文件以测试安装脚本构造。
     */
    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 验证合法包名通过校验，包含注入字符或非法段名的包名被拒绝。
     */
    @Test
    fun isValidPackageName_rejectsInjectionAndAcceptsNormalPackages() {
        assertTrue(RootShellHelper.isValidPackageName("io.cratebackup.app"))
        assertTrue(RootShellHelper.isValidPackageName("com.tencent.mm"))
        assertFalse(RootShellHelper.isValidPackageName("com.evil;rm -rf /"))
        assertFalse(RootShellHelper.isValidPackageName("../etc/passwd"))
        assertFalse(RootShellHelper.isValidPackageName("singleword"))
    }

    /**
     * 验证单引号转义逻辑能够安全包裹包含空格与单引号的路径。
     */
    @Test
    fun quoteShellArg_escapesSingleQuotesAndSpaces() {
        val quoted = RootShellHelper.quoteShellArg("/sdcard/My Backups/a'b.cbak")
        assertEquals("'/sdcard/My Backups/a'\"'\"'b.cbak'", quoted)
    }

    /**
     * 验证 `pm list users` 输出解析：准确识别主空间、MIUI/HyperOS 999 分身与工作空间 10。
     */
    @Test
    fun parsePmListUsers_identifiesMainClonedAndWorkProfiles() {
        val stdout = """
            Users:
                UserInfo{0:机主:c13} running
                UserInfo{10:工作资料:1030} running
                UserInfo{999:XSpace:800010} running
        """.trimIndent()

        val users = RootShellHelper.parsePmListUsers(stdout)
        assertEquals(
            listOf(
                0 to "主空间",
                10 to "工作空间 #10",
                999 to "分身 #999"
            ),
            users
        )
    }

    /**
     * 验证 `pm list packages --user <uid>` 输出解析能够提取合法包名并忽略无效行。
     */
    @Test
    fun parsePmListPackages_extractsValidPackageNames() {
        val stdout = """
            package:com.tencent.mm
            package:com.eg.android.AlipayGphone
            package:invalid;rm -rf /
            noise line
        """.trimIndent()

        val pkgs = RootShellHelper.parsePmListPackages(stdout)
        assertEquals(setOf("com.tencent.mm", "com.eg.android.AlipayGphone"), pkgs)
    }

    /**
     * 验证 `dumpsys package` 输出按目标用户段提取可恢复的已授予运行时权限，排除未授予权限、其他用户权限和设备日志特权。
     *
     * @return 无，断言失败时由 JUnit 将测试标记为失败。
     */
    @Test
    fun parseGrantedRuntimePermissions_scopesToTargetUserAndGrantedOnly() {
        val dumpsys = """
            User 0: ceDataInode=12345 installed=true
              runtime permissions:
                android.permission.CAMERA: granted=true, flags=[ USER_SET ]
                android.permission.READ_CONTACTS: granted=false, flags=[ USER_SET ]
                android.permission.READ_LOGS: granted=true, flags=[ USER_SET ]
            User 999: ceDataInode=67890 installed=true
              runtime permissions:
                android.permission.ACCESS_FINE_LOCATION: granted=true, flags=[ USER_SET ]
                android.permission.RECORD_AUDIO: granted=true, flags=[ USER_SET ]
                android.permission.CAMERA: granted=false, flags=[ USER_SET ]
        """.trimIndent()

        assertEquals(
            listOf("android.permission.CAMERA"),
            RootShellHelper.parseGrantedRuntimePermissions(dumpsys, 0)
        )
        assertEquals(
            listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.RECORD_AUDIO"),
            RootShellHelper.parseGrantedRuntimePermissions(dumpsys, 999)
        )
    }

    /**
     * 验证权限恢复过滤器兼容旧归档并排除 `READ_LOGS`，防止恢复流程重新授予设备日志访问权限。
     *
     * @return 无；断言合法权限去重保留且日志特权与非法权限被过滤。
     */
    @Test
    fun filterRestorableRuntimePermissions_excludesDeviceLogPermissionFromLegacyArchives() {
        assertEquals(
            listOf("android.permission.CAMERA"),
            RootShellHelper.filterRestorableRuntimePermissions(
                listOf(
                    "android.permission.CAMERA",
                    "android.permission.READ_LOGS",
                    "android.permission.CAMERA",
                    "invalid permission"
                )
            )
        )
    }

    /**
     * 验证明文 XML `settings_ssaid.xml` 可正确提取 SSAID，而 Android 12+ ABX 二进制内容安全返回 `null`。
     */
    @Test
    fun parsePlaintextSsaid_readsPlainXmlAndSkipsBinaryAbx() {
        val xml = """
            <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
            <settings version="-1">
              <setting id="1" name="10234" value="a1b2c3d4e5f60708" package="com.tencent.mm" />
            </settings>
        """.trimIndent()

        assertEquals("a1b2c3d4e5f60708", RootShellHelper.parsePlaintextSsaid(xml, "com.tencent.mm"))
        assertNull(RootShellHelper.parsePlaintextSsaid(xml, "com.other.app"))
        assertNull(RootShellHelper.parsePlaintextSsaid("ABX\u0000binary-content", "com.tencent.mm"))
    }

    /**
     * 验证单 APK 与多 Split APK 分别生成带 `--user <uid>` 的 `pm install` 与 `pm install-create` 会话脚本。
     */
    @Test
    fun buildInstallApksScript_includesUserIdForSingleAndSplitApks() {
        val baseApk = tempFolder.newFile("base.apk").apply { writeBytes(ByteArray(128)) }
        val singleScript = RootShellHelper.buildInstallApksScript(999, listOf(baseApk))
        assertTrue(singleScript.startsWith("pm install --user 999 -r -g "))

        val splitApk = tempFolder.newFile("split_arm64.apk").apply { writeBytes(ByteArray(64)) }
        val splitScript = RootShellHelper.buildInstallApksScript(999, listOf(baseApk, splitApk))
        assertTrue(splitScript.contains("pm install-create --user 999 -r -g -S 192"))
        assertTrue(splitScript.contains("pm install-write"))
        assertTrue(splitScript.contains("pm install-commit"))
    }

    /**
     * 验证单次 `su` 批处理暂存脚本使用 tar 管道规避 `cp -a` 携带源应用 SELinux MCS 标签的问题，
     * 保留 `no_backup` 目录，并包含 `restorecon -RF` 与 `chcon -R` 上下文修复。
     */
    @Test
    fun buildBatchedBackupStageScript_combinesAllRootStepsIntoSingleScript() {
        val script = RootShellHelper.buildBatchedBackupStageScript(
            userId = 999,
            packageName = "com.tencent.mm",
            stagingRootDirPath = "/data/user/0/io.cratebackup.app/cache/stage_u999",
            callerUid = 10256
        )
        assertTrue(script.contains("am force-stop --user 999 'com.tencent.mm'"))
        assertTrue(script.contains("tar -C '/data/user/999/com.tencent.mm'"))
        assertTrue(script.contains("tar -C '/data/user_de/999/com.tencent.mm'"))
        assertTrue(script.contains("tar -C '/data/media/999/Android/data/com.tencent.mm'"))
        assertTrue(script.contains("tar -C '/data/media/999/Android/obb/com.tencent.mm'"))
        assertTrue(script.contains("tar -C '/data/media/999/Android/media/com.tencent.mm'"))
        assertFalse(script.contains("cp -a"))
        assertFalse(script.contains("no_backup"))
        assertTrue(script.contains("dumpsys package 'com.tencent.mm'"))
        assertTrue(script.contains("head -c 4 '/data/system/users/999/settings_ssaid.xml' | grep -q '<?xm'"))
        assertTrue(script.contains("chown -R 10256:10256 '/data/user/0/io.cratebackup.app/cache/stage_u999'"))
        val chconIdx = script.indexOf("chcon -R")
        val restoreconIdx = script.indexOf("restorecon -RF '/data/user/0/io.cratebackup.app/cache/stage_u999'")
        assertTrue(chconIdx >= 0)
        assertTrue(restoreconIdx > chconIdx)
        assertTrue(script.contains("@@STAGE:data_ce"))
        assertTrue(script.contains("ls -A '/data/user/999/com.tencent.mm'"))
        assertTrue(script.contains("case \"\$b\" in cache|code_cache|lib) continue ;; esac"))
        assertEquals("正在暂存应用私有数据 (CE)", RootShellHelper.mapStageMarkerToLabel("@@STAGE:data_ce"))
        assertNull(RootShellHelper.mapStageMarkerToLabel("普通日志输出"))
    }

    /**
     * 验证 `du -sk` 批量输出解析：准确聚合多用户 CE、DE 与外部 data/obb/media 大小，
     * 且支持 30GB+（超过 32 位 `Int.MAX_VALUE`）大应用不发生整型溢出。
     */
    @Test
    fun parseBatchedDuOutput_aggregatesMultiUserAndLarge30GbAppsWithoutOverflow() {
        val thirtyTwoGbKib = 32L * 1024L * 1024L // 32 GiB in KiB
        val stdout = """
            $thirtyTwoGbKib	/data/user/0/com.tencent.mm
            4096	/data/user_de/0/com.tencent.mm
            1048576	/data/media/0/Android/data/com.tencent.mm
            524288	/data/media/0/Android/obb/com.tencent.mm
            2048	/data/media/0/Android/media/com.tencent.mm
            102400	/data/user/999/com.tencent.mm
            1024	/data/user/0/invalid_single
            badline
        """.trimIndent()

        val map = RootShellHelper.parseBatchedDuOutput(stdout)
        val expectedUser0 = (thirtyTwoGbKib + 4096L + 1048576L + 524288L + 2048L) * 1024L
        assertTrue(expectedUser0 > Int.MAX_VALUE.toLong())
        assertEquals(expectedUser0, map["0:com.tencent.mm"])
        assertEquals(102400L * 1024L, map["999:com.tencent.mm"])
        assertEquals(2, map.size)
    }

    /**
     * 验证双主题枚举 [AppThemeStyle] 标签定义与 [BackupSettings] 默认主题风格。
     */
    @Test
    fun appThemeStyle_hasExpectedLabelsAndDefault() {
        assertEquals("卡通纸箱工坊", AppThemeStyle.CARTOON_CRAFT.label)
        assertEquals("Material Design 3", AppThemeStyle.MATERIAL_YOU.label)
        assertEquals(AppThemeStyle.CARTOON_CRAFT, BackupSettings().themeStyle)
    }

    /**
     * 验证分身用户的 CE、DE 都在强停后准备，各自沿用目标属主与 MCS 标签，全部准备成功才发布。
     * 标签修复只向 chcon 传入一个暂存目录，避免大目录展开超出参数上限，修复失败必须在发布前退出。
     *
     * @return 无返回值。用 JUnit 临时目录下的路径构造脚本，在当前线程检查，断言失败由 JUnit 报告。
     */
    @Test
    fun buildRestorePrivateDataScript_restoresBothCeAndDeWithBoundedSelinuxRepair() {
        val ceSource = File(tempFolder.root, "data_ce").absolutePath
        val deSource = File(tempFolder.root, "data_de").absolutePath
        val script = RootShellHelper.buildRestorePrivateDataScript(
            userId = 999,
            packageName = "com.example.demo",
            unpackedCeDirPath = ceSource,
            unpackedDeDirPath = deSource
        )
        assertApplyCommandsInOrder(
            script,
            "user=999",
            "pkg='com.example.demo'",
            "base=/data/user_de/\$user",
            "ce) parent=/data/user/\$user ;;",
            "de) parent=\$base ;;",
            "dst=\"\$parent/\$pkg\"",
            "prepare() {",
            "select_tree \"\$1\"",
            "owner=\$(stat -c '%u:%g' \"\$dst\") || exit 42",
            "label=\$(ls -Zd \"\$dst\" | awk '{print \$1}')",
            "case \"\$label\" in u:object_r:*:s0*) ;; *) exit 43;; esac",
            "ce|de) [ \"\${owner%:*}\" = \"\$appuid\" ] || exit 42; mode='u+rwX,go-rwx' ;;",
            "cp -R -- \"\$src/.\" \"\$slot/new/\" || exit 40",
            "chown -R \"\$owner\" \"\$slot/new\" && chmod -R \"\$mode\" \"\$slot/new\" || exit 43",
            "chcon -R \"\$label\" \"\$slot/new\" || exit 43",
            "apply) ;;",
            "am force-stop --user \"\$user\" \"\$pkg\" || exit 42",
            "prepare ce ${RootShellHelper.quoteShellArg(ceSource)} || exit 40",
            "prepare de ${RootShellHelper.quoteShellArg(deSource)} || exit 40",
            "move_entries \"\$dst\" \"\$slot/old\"",
            "for key in ce de data obb media; do",
            "select_tree \"\$key\"",
            "move_entries \"\$slot/new\" \"\$dst\""
        )
        assertFalse(script.contains("-exec restorecon -F {} +"))
        assertFalse(script.contains("restorecon -RF"))
    }

    /**
     * 验证大目录恢复会获得随数据量增长的超时时间，并限制在 45 分钟以内，防止 4GB 级应用数据被固定两分钟误杀。
     *
     * @return 无；断言失败时由 JUnit 将测试标记为失败。
     */
    @Test
    fun estimateRestoreTimeoutMs_scalesWithDataSizeAndHasUpperBound() {
        val smallDir = tempFolder.newFolder("small_restore")
        val smallFile = File(smallDir, "small.bin").apply { writeBytes(ByteArray(1)) }
        val smallTimeout = RootShellHelper.estimateRestoreTimeoutMs(listOf(smallDir))

        val largeDir = tempFolder.newFolder("large_restore")
        RandomAccessFile(File(largeDir, "large.bin"), "rw").use { file ->
            file.setLength(20L * 1024L * 1024L * 1024L)
        }
        val largeTimeout = RootShellHelper.estimateRestoreTimeoutMs(listOf(largeDir))

        assertTrue(smallFile.exists())
        assertTrue(largeTimeout > smallTimeout)
        assertEquals(45L * 60L * 1_000L, largeTimeout)
    }

    /**
     * 验证系统 `diskstats_cache.json` 读取与 `GET_USAGE_STATS` 授权脚本及定点分身 `du -sk` 脚本构造的安全性。
     */
    @Test
    fun buildDiskStatsAndScopedDuScripts_validateInputsAndScopeStrictly() {
        val withGrant = RootShellHelper.buildDiskStatsAndUsageStatsScript(
            selfPackageName = "io.cratebackup.app",
            grantUsageStats = true
        )
        assertTrue(withGrant.contains("appops set 'io.cratebackup.app' GET_USAGE_STATS allow"))
        assertTrue(withGrant.contains("cat /data/system/diskstats_cache.json"))

        val withoutGrant = RootShellHelper.buildDiskStatsAndUsageStatsScript(
            selfPackageName = "io.cratebackup.app",
            grantUsageStats = false
        )
        assertFalse(withoutGrant.contains("appops set"))
        assertTrue(withoutGrant.contains("cat /data/system/diskstats_cache.json"))

        val scopedDu = RootShellHelper.buildScopedDuScript(
            mapOf(999 to listOf("com.tencent.mm", "bad;rm -rf /"))
        )
        assertTrue(scopedDu.contains("'/data/user/999/com.tencent.mm'"))
        assertTrue(scopedDu.contains("'/data/media/999/Android/data/com.tencent.mm'"))
        assertFalse(scopedDu.contains("rm -rf"))
        assertFalse(scopedDu.contains("/*"))
    }

    /**
     * 验证已有外部包目录沿用原属主，缺失时以应用 UID 和父目录 GID 创建，并将目标标签赋给暂存树。
     * 防止恢复时覆盖已有属主，或把属主为 Root 的外部目录当作普通应用目录发布。
     *
     * @return 无返回值。使用 JUnit 临时目录构造脚本，在当前线程检查，断言失败由 JUnit 报告。
     */
    @Test
    fun buildRestoreExternalMediaScript_preservesExistingOwnerOrUsesAppUidWithParentGid() {
        val srcDir = tempFolder.newFolder("ext_data_src")
        val script = RootShellHelper.buildRestoreExternalMediaScript(
            listOf(srcDir to "/data/media/0/Android/data/com.example.demo")
        )
        assertApplyCommandsInOrder(
            script,
            "user=0",
            "pkg='com.example.demo'",
            "data|obb|media) parent=/data/media/\$user/Android/\$kind ;;",
            "dst=\"\$parent/\$pkg\"",
            "prepare() {",
            "select_tree \"\$1\"",
            "if [ ! -d \"\$dst\" ]; then",
            "gid=\$(stat -c %g \"\$parent\") || exit 42",
            "mkdir -m 700 \"\$dst\" || exit 42",
            "chown \"\$appuid:\$gid\" \"\$dst\" && chmod 2770 \"\$dst\" && restorecon -F \"\$dst\" || exit 43",
            "fi",
            "owner=\$(stat -c '%u:%g' \"\$dst\") || exit 42",
            "label=\$(ls -Zd \"\$dst\" | awk '{print \$1}')",
            "*) [ \"\${owner%:*}\" != 0 ] || exit 42; mode='ug+rwX,o-rwx' ;;",
            "chown -R \"\$owner\" \"\$slot/new\" && chmod -R \"\$mode\" \"\$slot/new\" || exit 43",
            "chcon -R \"\$label\" \"\$slot/new\" || exit 43",
            "apply) ;;",
            "appuid=\$(pm list packages -U --user \"\$user\" \"\$pkg\" | awk -v p=\"package:\$pkg\" '\$1==p {sub(/^uid:/,\"\",\$2); print \$2}')",
            "case \"\$appuid\" in ''|*[!0-9]*|0) exit 42;; esac",
            "prepare data ${RootShellHelper.quoteShellArg(srcDir.absolutePath)} || exit 40",
            "move_entries \"\$slot/new\" \"\$dst\""
        )
        assertFalse(script.contains("-exec restorecon -F {} +"))
    }

    /**
     * 验证 Root 直读 CLI 只归还非链接普通文件的权限，防止递归授权、吞掉授权错误或覆盖 CLI 退出码。
     *
     * @return 无返回值。同步检查生成的脚本，断言失败由 JUnit 报告。
     */
    @Test
    fun buildRootNativeBackupCliScript_propagatesChownFailureAndCliExitCode() {
        val target = "/storage/emulated/0/CrateBackup/demo.cbak"
        val script = RootShellHelper.buildRootNativeBackupCliScript(
            cliExecutablePath = "/data/app/libcratebackup_cli.so",
            requestJsonPath = "/data/user/0/io.cratebackup.app/cache/req.json",
            chownTargets = listOf(target),
            callerUid = 10256
        )
        assertEquals(
            "'/data/app/libcratebackup_cli.so' --request '/data/user/0/io.cratebackup.app/cache/req.json' ; " +
                "RC=\$? ; CHOWN_RC=0 ; " +
                "if [ -f '$target' ] && [ ! -L '$target' ]; then " +
                "chown 10256:10256 -- '$target' 2>/dev/null || CHOWN_RC=\$? ; " +
                "chmod u+rw -- '$target' 2>/dev/null || CHOWN_RC=\$? ; " +
                "elif [ -e '$target' ] || [ -L '$target' ]; then CHOWN_RC=1 ; fi ; " +
                "if [ \"\$RC\" -ne 0 ]; then exit \"\$RC\"; fi ; exit \"\$CHOWN_RC\"",
            script
        )
    }

    /**
     * 验证备份前只尽力停止目标应用，强停失败、进程复活或进程表读取失败都不会输出业务失败并拦截后续打包。
     * @return 无返回值。同步检查生成脚本，断言失败由 JUnit 报告。
     */
    @Test
    fun stopBeforeRootBackupUsesBestEffortAndDoesNotBlockPacking() {
        val script = RootShellHelper.buildStopBeforeRootBackupScript(999, "com.tencent.mm")
        val stop = script.indexOf("am force-stop --user 999 'com.tencent.mm' >/dev/null 2>&1")
        val inspect = script.indexOf("ps -A -w -o UID,ARGS")
        val stoppedCheck = script.indexOf("dumpsys package 'com.tencent.mm'")
        val continueMarker = script.indexOf("# 强停只是最佳努力")
        assertTrue(inspect >= 0 && stoppedCheck > inspect && stop > stoppedCheck && continueMarker > stop)
        assertTrue(script.contains("if (int(\$1 / 100000) != user) next"))
        assertTrue(script.contains("\$2 == pkg || index(\$2, pkg \":\") == 1"))
        assertTrue(script.contains("stat -c %u -- '/data/user/999/com.tencent.mm'"))
        assertTrue(script.contains("stat -c %u -- '/data/user_de/999/com.tencent.mm'"))
        assertTrue(script.contains("uid > 0 && \$1 == uid && index(\$2, pkg \".\") == 1"))
        assertTrue(script.contains("backup_app_idle && sleep 0.25 && backup_app_idle && sleep 0.25 && backup_app_idle"))
        assertTrue(script.contains("if [ \"\$stop_state\" = 1 ]; then"))
        assertTrue(script.contains("for attempt in 1 2 3; do"))
        assertTrue(script.contains("am force-stop --user 999 'com.tencent.mm' >/dev/null 2>&1 || { stop_state=2; break; }"))
        assertFalse(script.contains("@@RESULT:"))
        assertFalse(script.contains("应用强停后仍在运行或被系统重新拉起"))
        assertFalse(script.contains("exit 0"))
    }

    /** 验证直读目录探测只枚举元信息，防止在打包开始前再次强停已由用户手动停止的应用。 */
    @Test
    fun directRootProbeDoesNotChangeTargetRunningState() {
        val script = RootShellHelper.buildDirectRootProbeScript(0, "com.tencent.mm", "/tmp/stage/meta", 10256)
        assertFalse(script.contains("force-stop"))
        assertTrue(script.contains("@@HAS:ce"))
        assertTrue(script.contains("dumpsys package 'com.tencent.mm'"))
    }

    /**
     * 按顺序检查实际应用阶段的命令，防止提交和回滚子脚本中重复的函数定义掩盖应用阶段漏掉的步骤。
     *
     * @param script 兼容入口生成的完整事务脚本。
     * @param expected 去除首尾空白后应按序出现的完整命令行，允许其间包含其他步骤。
     * @return 无返回值。同步读取内存中的文本，缺失或乱序时由 JUnit 指出首个未匹配的命令。
     */
    private fun assertApplyCommandsInOrder(script: String, vararg expected: String) {
        val applyScript = script.substringBefore("\n) && (\n", missingDelimiterValue = "")
        val lines = applyScript.lineSequence().map { it.trim() }.iterator()
        for (command in expected) {
            assertTrue("应用阶段缺少命令或顺序错误：$command", lines.asSequence().any { it == command })
        }
    }

    /**
     * 验证饱和算术与 `parseBatchedDuOutput` 在极端大数值下不会发生 `Long` 溢出回绕为负数。
     */
    @Test
    fun saturatingArithmeticAndDuParsing_guardAgainstLongOverflow() {
        assertEquals(Long.MAX_VALUE, RootShellHelper.saturatingAdd(Long.MAX_VALUE - 5L, 100L))
        assertEquals(Long.MAX_VALUE, RootShellHelper.saturatingMultiply(Long.MAX_VALUE / 2L, 4L))

        val hugeKib = Long.MAX_VALUE / 10L
        val stdout = """
            $hugeKib	/data/user/0/com.example.huge
            $hugeKib	/data/user_de/0/com.example.huge
        """.trimIndent()
        val totals = RootShellHelper.parseBatchedDuOutput(stdout)
        assertEquals(Long.MAX_VALUE, totals["0:com.example.huge"])
    }
}
