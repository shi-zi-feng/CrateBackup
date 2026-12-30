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
     * 验证运行时权限 Root 脚本在单项授予失败后仍继续执行后续权限，并以非零终态和受控标记暴露失败。
     *
     * 该回归保护恢复结果不再把 `pm grant` 失败吞掉后伪装成权限全部还原成功。
     * @return 无；脚本结构不满足失败传播契约时由 JUnit 报告。
     */
    @Test
    fun buildRegrantRuntimePermissionsScript_reportsFailuresWithoutSkippingLaterPermissions() {
        val script = RootShellHelper.buildRegrantRuntimePermissionsScript(
            userId = 10,
            packageName = "com.example.app",
            permissions = listOf("android.permission.CAMERA", "android.permission.RECORD_AUDIO")
        )

        assertTrue(script.contains("if ! pm grant --user 10 'com.example.app' 'android.permission.CAMERA'"))
        assertTrue(script.contains("@@PERMISSION_FAILED:android.permission.CAMERA"))
        assertTrue(script.contains("@@PERMISSION_FAILED:android.permission.RECORD_AUDIO"))
        assertTrue(script.contains("exit \$failed"))
        assertFalse(script.contains("|| true"))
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
        assertTrue(script.contains("set -o pipefail || exit 6"))
        assertTrue(script.contains("contents=\$(ls -A '/data/user/999/com.tencent.mm' 2>/dev/null) || exit 7"))
        assertTrue(script.contains("cp -r \"\$f\" '/data/user/0/io.cratebackup.app/cache/stage_u999/data_ce'/ 2>/dev/null || exit 8"))
    }

    /**
     * 验证 Root 直读探测只有成功枚举后才报告目录非空，防止失败被误判为空数据。
     * @return 无返回值。只检查生成命令文本，断言失败由 JUnit 报告。
     */
    @Test
    fun directRootProbe_reportsDataOnlyAfterSuccessfulListing() {
        val script = RootShellHelper.buildDirectRootProbeScript(
            userId = 999,
            packageName = "com.tencent.mm",
            metaDirPath = "/data/local/tmp/cratebackup/meta",
            callerUid = 10256
        )

        for ((path, marker) in mapOf(
            "/data/user/999/com.tencent.mm" to "ce",
            "/data/user_de/999/com.tencent.mm" to "de",
            "/data/media/999/Android/data/com.tencent.mm" to "ext_data",
            "/data/media/999/Android/obb/com.tencent.mm" to "ext_obb",
            "/data/media/999/Android/media/com.tencent.mm" to "ext_media"
        )) {
            assertTrue(
                script.contains(
                    "if [ -d '$path' ]; then contents=\$(ls -A '$path' 2>/dev/null) || exit 7; " +
                        "if [ -n \"\$contents\" ]; then echo '@@HAS:$marker'; fi; fi;"
                )
            )
        }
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
     * 验证 CE 和 DE 直接恢复命令强停应用、复制数据并修复应用属主与 SELinux 标签。
     * @return 无返回值。检查内存中的脚本文本，断言失败由 JUnit 报告。
     */
    @Test
    fun buildRestorePrivateDataScript_restoresBothCeAndDeWithBoundedSelinuxRepair() {
        val script = RootShellHelper.buildRestorePrivateDataScript(
            userId = 999,
            packageName = "com.example.demo",
            unpackedCeDirPath = "/data/local/tmp/unpacked/data_ce",
            unpackedDeDirPath = "/data/local/tmp/unpacked/data_de"
        )
        assertTrue(script.contains("am force-stop --user 999 'com.example.demo'"))
        assertTrue(script.contains("stat -c '%u:%g' '/data/user/999/com.example.demo'"))
        assertTrue(script.contains("'/data/user/999/com.example.demo'"))
        assertTrue(script.contains("'/data/user_de/999/com.example.demo'"))
        assertTrue(script.contains("chown -R"))
        assertTrue(script.contains("APP_CONTEXT=\$(ls -Zd '/data/user/999/com.example.demo' 2>/dev/null | awk '{print \$1}')"))
        assertTrue(script.contains("chcon -R \"\$APP_CONTEXT\" '/data/user/999/com.example.demo'"))
        assertTrue(script.contains("find '/data/user/999/com.example.demo' -print0 | xargs -0 -n 32 restorecon -F"))
        assertTrue(script.contains("find '/data/user_de/999/com.example.demo' -print0 | xargs -0 -n 32 restorecon -F"))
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
     * 验证已有外部包目录沿用原属主，缺失时取应用 UID 与父目录 GID，并修复 SELinux 标签。
     * @return 无返回值。检查内存中的脚本文本，断言失败由 JUnit 报告。
     */
    @Test
    fun buildRestoreExternalMediaScript_preservesExistingOwnerOrUsesAppUidWithParentGid() {
        val srcDir = tempFolder.newFolder("ext_data_src")
        val script = RootShellHelper.buildRestoreExternalMediaScript(
            listOf(srcDir to "/data/media/0/Android/data/com.example.demo")
        )
        val existingOwnerIdx = script.indexOf("if [ -d '/data/media/0/Android/data/com.example.demo' ]; then OWNER=\$(stat -c '%u:%g' '/data/media/0/Android/data/com.example.demo' 2>/dev/null) ; fi")
        val mkdirIdx = script.indexOf("mkdir -p '/data/media/0/Android/data/com.example.demo'")
        assertTrue("必须在 mkdir -p 前探测目标属主", existingOwnerIdx in 0 until mkdirIdx)
        assertTrue(script.contains("if [ -z \"\$OWNER\" ] || [ \"\$OWNER\" = '0:0' ]; then"))
        assertTrue(script.contains("APP_UID=\$(stat -c '%u' '/data/user/0/com.example.demo' 2>/dev/null)"))
        assertTrue(script.contains("PARENT_GID=\$(stat -c '%g' '/data/media/0/Android/data' 2>/dev/null)"))
        assertTrue(script.contains("OWNER=\"\$APP_UID:\$PARENT_GID\""))
        assertTrue(script.contains("else OWNER=\$(stat -c '%u:%g' '/data/media/0/Android/data' 2>/dev/null) ; fi"))
        assertTrue(script.contains("chown -R \"\$OWNER\" '/data/media/0/Android/data/com.example.demo'"))
        assertTrue(script.contains("find '/data/media/0/Android/data/com.example.demo' -print0 | xargs -0 -n 32 restorecon -F"))
        assertFalse(script.contains("-exec restorecon -F {} +"))
    }

    /**
     * 验证同一恢复脚本拒绝混合不同应用的外部目标，避免 Root Shell 跨包复制目录。
     * @return 无返回值。断言检查纯文本脚本，失败由 JUnit 报告。
     */
    @Test
    fun buildRestoreExternalMediaScript_rejectsMixedApplicationTargets() {
        val source = tempFolder.newFolder("mixed_external_source")
        val script = RootShellHelper.buildRestoreExternalMediaScript(
            listOf(
                source to "/data/media/0/Android/data/com.example.first",
                source to "/data/media/0/Android/obb/com.example.second"
            )
        )

        assertEquals("exit 40", script)
    }

    /**
     * 验证 Root 直读 CLI 脚本不会用 `|| true` 吞掉 `chown`/`chmod` 失败，且在 CLI 退出码非零时优先返回 CLI 错误码。
     */
    @Test
    fun buildRootNativeBackupCliScript_propagatesChownFailureAndCliExitCode() {
        val script = RootShellHelper.buildRootNativeBackupCliScript(
            cliExecutablePath = "/data/app/libcratebackup_cli.so",
            requestJsonPath = "/data/user/0/io.cratebackup.app/cache/req.json",
            chownTargets = listOf("/storage/emulated/0/CrateBackup/demo.cbak"),
            callerUid = 10256
        )
        assertFalse(script.contains("|| true"))
        assertTrue(script.contains("CHOWN_RC=0"))
        assertTrue(script.contains("chown -R 10256:10256 '/storage/emulated/0/CrateBackup/demo.cbak' 2>/dev/null || CHOWN_RC=\$?"))
        assertTrue(script.contains("chmod -R u+rwX '/storage/emulated/0/CrateBackup/demo.cbak' 2>/dev/null || CHOWN_RC=\$?"))
        assertTrue(script.contains("if [ \"\$RC\" -ne 0 ]; then exit \"\$RC\"; fi ; exit \"\$CHOWN_RC\""))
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
