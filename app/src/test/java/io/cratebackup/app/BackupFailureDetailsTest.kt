package io.cratebackup.app

import io.cratebackup.app.data.BackupFailureStore
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.BackupFailureDetails
import io.cratebackup.app.domain.BackupFailureRecord
import io.cratebackup.app.domain.BackupMode
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 覆盖备份失败原因脱敏、归因提示、通知摘要、展示映射及失败索引兼容读写的单元测试。
 */
class BackupFailureDetailsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 验证原始失败原因在面对空白、换行、超长内容及敏感凭据（密码、口令、令牌、Bearer）时能安全脱敏，
     * 防止敏感信息泄露到持久化索引、通知栏与剪贴板。
     */
    @Test
    fun sanitizeFailureReason_masksSecretsAndNormalizesWhitespace() {
        assertEquals("未知错误", BackupFailureDetails.sanitizeFailureReason("   \n\r "))

        val raw = "auth failed password=mySecret123 passphrase: 'pass phrase' token=tok_abc Authorization: Bearer eyJhbGciOiJIUzI1NiJ9"
        val sanitized = BackupFailureDetails.sanitizeFailureReason(raw)
        assertFalse(sanitized.contains("mySecret123"))
        assertFalse(sanitized.contains("pass phrase"))
        assertFalse(sanitized.contains("tok_abc"))
        assertFalse(sanitized.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(sanitized.contains("password=***"))
        assertTrue(sanitized.contains("passphrase:***"))
        assertTrue(sanitized.contains("token=***"))
        assertTrue(sanitized.contains("Bearer ***"))

        val oversized = "x".repeat(520)
        val truncated = BackupFailureDetails.sanitizeFailureReason(oversized)
        assertEquals(401, truncated.length)
        assertTrue(truncated.endsWith("…"))
    }

    /**
     * 验证各类底层错误关键词均能映射为面向用户的可读排查建议，防止回归为无意义的空白或错误提示。
     */
    @Test
    fun possibleCauseForReason_mapsCommonFailureKeywords() {
        assertTrue(BackupFailureDetails.possibleCauseForReason("write failed: ENOSPC").contains("空间不足"))
        assertTrue(BackupFailureDetails.possibleCauseForReason("Permission denied").contains("权限"))
        assertTrue(BackupFailureDetails.possibleCauseForReason("invalid passphrase").contains("口令"))
        assertTrue(BackupFailureDetails.possibleCauseForReason("No such file or directory").contains("卸载"))
        assertTrue(BackupFailureDetails.possibleCauseForReason("command timeout").contains("超时"))
        assertTrue(BackupFailureDetails.possibleCauseForReason("Rust native error").contains("原生备份引擎"))
        assertTrue(BackupFailureDetails.possibleCauseForReason("unexpected io error").contains("请按错误信息检查"))
    }

    /** 验证新旧原生引擎的源文件变化提示均归为应用仍在写入，防止误报应用已卸载。 */
    @Test
    fun possibleCauseForReason_explainsChangingBackupSources() {
        for (reason in listOf("备份期间源文件发生变化：data_ce/000259.log", "file changed between scan and pack")) {
            val cause = BackupFailureDetails.possibleCauseForReason(reason)
            assertTrue(cause.contains("写入或轮换文件"))
            assertFalse(cause.contains("卸载"))
        }
    }

    /** 验证系统拉起进程的提示保留手动停止路径，防止把系统重启应用误报为权限故障。 */
    @Test
    fun possibleCauseForReason_explainsManuallyStoppingRestartedApp() {
        val cause = BackupFailureDetails.possibleCauseForReason("应用强停后仍在运行或被系统重新拉起")
        assertTrue(cause.contains("应用信息"))
        assertTrue(cause.contains("强行停止"))
        assertFalse(cause.contains("授权"))
    }

    /**
     * 验证通知栏摘要在空列表、少量失败、超出上限与重复名称场景下的文本拼装符合预期。
     */
    @Test
    fun buildFailureSummaryText_formatsCompactReadableNames() {
        assertEquals("", BackupFailureDetails.buildFailureSummaryText(emptyList()))
        assertEquals("失败：微信、QQ", BackupFailureDetails.buildFailureSummaryText(listOf("微信", "QQ", "微信", " ")))
        assertEquals(
            "失败：微信、QQ、相册 等 4 个应用",
            BackupFailureDetails.buildFailureSummaryText(listOf("微信", "QQ", "相册", "短信"), maxNames = 3)
        )
    }

    /**
     * 验证运行时失败映射优先复用持久化记录元数据，对未落盘项安全回退至已知应用、扩展标签或解析 `appKey`，
     * 并保持稳定排序与原因脱敏。
     */
    @Test
    fun mapActiveFailuresToRecords_mergesPersistedAndFallbackMetadata() {
        val persisted = BackupFailureRecord(
            appKey = "999:com.example.chat",
            packageName = "com.example.chat",
            appName = "聊天分身",
            userId = 999,
            userLabel = "分身 #999",
            sessionId = "batch_1",
            sessionLabel = "晚间备份",
            createdAtEpochMs = 5000L,
            backupMode = BackupMode.ROOT,
            reason = "permission denied",
            possibleCause = "请检查 Root 授权"
        )
        val knownApp = AppItem(
            packageName = "com.example.notes",
            appName = "笔记",
            versionName = "1.0",
            versionCode = 1L,
            apkPaths = listOf("/notes.apk"),
            estimatedSizeBytes = 1024L,
            isSystemApp = false,
            accentColors = emptyList()
        )

        val records = BackupFailureDetails.mapActiveFailuresToRecords(
            failedPackages = linkedMapOf(
                "999:com.example.chat" to "permission denied password=1234",
                "0:com.example.notes" to "ENOSPC",
                "0:ext.photos" to "读取失败",
                "999:com.example.unknown" to "timeout"
            ),
            knownApps = mapOf(knownApp.appKey to knownApp),
            knownLabels = mapOf("0:ext.photos" to "相册照片"),
            persistedFailures = listOf(persisted),
            backupMode = BackupMode.SHIZUKU,
            fallbackTimestampMs = 4000L
        )

        assertEquals(4, records.size)
        // 最新持久化记录排在最前
        assertEquals("聊天分身", records[0].appName)
        assertEquals(5000L, records[0].createdAtEpochMs)
        assertEquals("分身 #999", records[0].userLabel)
        assertEquals("permission denied password=***", records[0].reason)
        assertEquals("请检查 Root 授权", records[0].possibleCause)

        // 其余项按兜底时间戳与名称排序
        val byKey = records.associateBy { it.appKey }
        assertEquals("笔记", byKey["0:com.example.notes"]?.appName)
        assertEquals("主空间", byKey["0:com.example.notes"]?.userLabel)
        assertEquals("相册照片", byKey["0:ext.photos"]?.appName)
        assertEquals("com.example.unknown", byKey["999:com.example.unknown"]?.appName)
        assertEquals("分身 #999", byKey["999:com.example.unknown"]?.userLabel)
        assertEquals(BackupMode.SHIZUKU, byKey["999:com.example.unknown"]?.backupMode)
    }

    /**
     * 验证导出至剪贴板的失败明细报告包含可读结构且再次对敏感字段执行脱敏防护。
     */
    @Test
    fun formatFailureClipboardText_generatesSanitizedReport() {
        val emptyText = BackupFailureDetails.formatFailureClipboardText("批次 A", emptyList())
        assertTrue(emptyText.contains("暂无失败记录"))

        val record = BackupFailureRecord(
            appKey = "0:com.example.bank",
            packageName = "com.example.bank",
            appName = "银行助手",
            userId = 0,
            userLabel = "主空间",
            sessionId = "s1",
            sessionLabel = "批次 A",
            createdAtEpochMs = 1_700_000_000_000L,
            backupMode = BackupMode.ROOT,
            reason = "token=secret_token_value denied",
            possibleCause = "请检查权限"
        )
        val report = BackupFailureDetails.formatFailureClipboardText("批次 A", listOf(record))
        assertTrue(report.contains("批次 A（共 1 项失败）"))
        assertTrue(report.contains("银行助手（com.example.bank）"))
        assertFalse(report.contains("secret_token_value"))
        assertTrue(report.contains("token=***"))
    }

    /**
     * 验证 [BackupFailureStore] 对缺字段旧 JSON、未知枚举值、损坏文件具备向后兼容降级能力，
     * 并在写入前自动脱敏敏感信息。
     */
    @Test
    fun failureStore_handlesLegacyJsonCorruptionAndSanitizesOnUpsert() = runTest {
        val indexFile = File(tempFolder.root, "legacy_failures.json")
        indexFile.writeText(
            """
            [
              { "sessionId": "old_1", "appKey": "0:com.example.legacy", "packageName": "com.example.legacy", "backupMode": "UNKNOWN_MODE" },
              { "sessionId": "", "appKey": "0:com.example.skip" }
            ]
            """.trimIndent(),
            Charsets.UTF_8
        )
        val store = BackupFailureStore(indexFile)
        val loaded = store.loadRecords()
        assertEquals(1, loaded.size)
        assertEquals(BackupMode.NON_ROOT, loaded[0].backupMode)
        assertEquals("主空间", loaded[0].userLabel)
        assertEquals("备份失败", loaded[0].reason)

        // 写入含敏感字段的记录时必须脱敏后落盘
        val inserted = BackupFailureRecord(
            appKey = "0:com.example.sec",
            packageName = "com.example.sec",
            appName = "安全测试",
            userId = 0,
            userLabel = "主空间",
            sessionId = "s_sec",
            sessionLabel = "安全批次",
            createdAtEpochMs = 200L,
            backupMode = BackupMode.ROOT,
            reason = "failed with passphrase=topsecret",
            possibleCause = ""
        )
        store.upsert(inserted)
        val rawJson = indexFile.readText(Charsets.UTF_8)
        assertFalse(rawJson.contains("topsecret"))
        assertTrue(rawJson.contains("passphrase=***"))

        // 损坏 JSON 文件应安全返回空列表
        indexFile.writeText("{not-valid-json", Charsets.UTF_8)
        assertTrue(store.loadRecords().isEmpty())
    }
}
