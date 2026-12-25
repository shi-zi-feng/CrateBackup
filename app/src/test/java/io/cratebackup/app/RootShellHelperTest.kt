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
     * 验证 CE/DE 私有数据恢复脚本强停目标应用、读取真实属主，并逐路径修正 SELinux 标签。
     *
     * 该断言防止恢复归档时复制进来的旧 MCS 分类留在嵌套文件上，避免相册偏好文件或数据库在重启后持续报 `EACCES`。
     *
     * @return 无返回值；当恢复脚本缺少 CE/DE 路径校正或仍依赖递归标签修复时，JUnit 会将测试判为失败。
     */
    @Test
    fun buildRestorePrivateDataScript_restoresBothCeAndDeWithChownAndRestorecon() {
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
        assertTrue(script.contains("find '/data/user/999/com.example.demo' -exec restorecon -F {} +"))
        assertTrue(script.contains("find '/data/user_de/999/com.example.demo' -exec restorecon -F {} +"))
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
}
