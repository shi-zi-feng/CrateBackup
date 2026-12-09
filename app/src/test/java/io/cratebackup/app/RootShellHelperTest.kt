package io.cratebackup.app

import io.cratebackup.app.data.RootShellHelper
import java.io.File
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
     * 验证 `dumpsys package` 输出按目标用户段准确提取已授予的运行时权限，排除未授予权限与其他用户权限。
     */
    @Test
    fun parseGrantedRuntimePermissions_scopesToTargetUserAndGrantedOnly() {
        val dumpsys = """
            User 0: ceDataInode=12345 installed=true
              runtime permissions:
                android.permission.CAMERA: granted=true, flags=[ USER_SET ]
                android.permission.READ_CONTACTS: granted=false, flags=[ USER_SET ]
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
     * 验证恢复私有数据脚本包含强停目标用户应用、读取 `stat -c '%u:%g'`、恢复 CE 与 DE 目录并执行 `chown` + `restorecon`。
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
        assertTrue(script.contains("restorecon -RF '/data/user/999/com.example.demo'"))
        assertTrue(script.contains("restorecon -RF '/data/user_de/999/com.example.demo'"))
    }
}
