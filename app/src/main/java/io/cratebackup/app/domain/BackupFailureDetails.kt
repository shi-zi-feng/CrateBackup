package io.cratebackup.app.domain

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 备份失败原因脱敏、可读性归因、通知摘要与展示记录映射的纯领域辅助函数集。
 *
 * 所有函数均无 Android Framework 依赖，可在 JVM 单元测试中直接验证；
 * 统一对失败原因执行敏感字段脱敏，防止密码、口令或令牌泄露到持久化索引、通知与剪贴板中。
 */
object BackupFailureDetails {
    /** 单条失败原因在持久化与界面展示中的最大字符数上限，避免超大异常堆栈撑爆 UI 与通知。 */
    private const val MAX_REASON_LENGTH = 400

    /** 匹配常见键值对形式敏感信息（密码、口令、令牌、密钥）的脱敏正则，跳过已由 Bearer 规则处理的令牌值。 */
    private val SENSITIVE_KEY_VALUE_REGEX = Regex(
        pattern = """(?i)\b(password|passwd|passphrase|pwd|token|access_token|refresh_token|secret|api_key|apikey|authorization)\b\s*([:=])\s*(?!bearer\b)("[^"]*"|'[^']*'|[^\s,;]+)""",
    )

    /** 匹配 HTTP `Bearer <token>` 形式的脱敏正则。 */
    private val BEARER_TOKEN_REGEX = Regex(
        pattern = """(?i)\bbearer\s+[A-Za-z0-9\-._~+/]+=*""",
    )

    /**
     * 对原始备份失败原因进行空白清理、敏感凭据脱敏与长度截断。
     *
     * @param rawReason 底层引擎或文件系统返回的原始错误描述。
     * @return 脱敏且可读的非空失败原因文本。
     */
    fun sanitizeFailureReason(rawReason: String): String {
        val collapsed = rawReason
            .replace('\r', ' ')
            .replace('\n', ' ')
            .trim()
        if (collapsed.isEmpty()) return "未知错误"

        val maskedBearer = BEARER_TOKEN_REGEX.replace(collapsed, "Bearer ***")
        val maskedKv = SENSITIVE_KEY_VALUE_REGEX.replace(maskedBearer) { match ->
            val key = match.groupValues[1]
            val sep = match.groupValues[2]
            "$key$sep***"
        }

        return if (maskedKv.length > MAX_REASON_LENGTH) {
            maskedKv.take(MAX_REASON_LENGTH).trimEnd() + "…"
        } else {
            maskedKv
        }
    }

    /**
     * 根据脱敏后的失败原因关键词推断面向用户的排查建议。纯文本分类，无磁盘访问。
     * 已发现的备份源发生变化时给出单独说明，避免把活跃应用的文件变化归为应用卸载。
     * 系统在强停后拉起应用时提示从系统应用信息页面手动停止。
     *
     * @param reason 已脱敏或原始的失败原因文本。
     * @return 可直接展示在 UI 与明细报告中的排查建议。
     */
    fun possibleCauseForReason(reason: String): String {
        val value = reason.lowercase(Locale.ROOT)
        return when {
            value.contains("no space") || value.contains("空间不足") || value.contains("enospc") ->
                "备份目录或暂存目录空间不足，请清理空间后重试。"
            value.contains("permission") || value.contains("denied") || value.contains("权限") || value.contains("eacces") ->
                "可能未授予 Root、Shizuku 或目录访问权限，请检查授权。"
            value.contains("password") || value.contains("passphrase") || value.contains("口令") || value.contains("decrypt") ->
                "加密口令不正确或当前加密设置不可用，请检查口令。"
            value.contains("应用强停后仍在运行或被系统重新拉起") ->
                "请在系统的应用信息中点「强行停止」，然后直接返回 CrateBackup 重试。"
            value.contains("备份期间源文件发生变化") || value.contains("file changed between scan and pack") ->
                "应用在备份期间仍在写入或轮换文件，未能读取到稳定的数据。若应用被系统拉起，可手动强行停止后重试。"
            value.contains("not found") || value.contains("no such file") || value.contains("未能采集") || value.contains("不存在") ->
                "应用可能已卸载、数据目录不可读，或本次未选择可访问的备份内容。"
            value.contains("timeout") || value.contains("超时") ->
                "文件访问、Root 命令或外部存储响应超时，请检查设备负载与存储连接。"
            value.contains("native") || value.contains("原生") || value.contains("rust") ->
                "原生备份引擎加载或执行失败，请检查安装包是否与设备架构匹配。"
            else ->
                "可能由目录访问失败、存储空间不足或应用数据变化引起，请按错误信息检查后重试。"
        }
    }

    /**
     * 构造用于通知栏与终态提示的精简失败应用名称摘要。
     *
     * 示例：
     * - 空列表 -> `""`
     * - `["微信", "QQ"]` -> `"失败：微信、QQ"`
     * - `["微信", "QQ", "相册", "短信"]`（`maxNames = 3`） -> `"失败：微信、QQ、相册 等 4 个应用"`
     *
     * @param failedNames 失败应用的可读显示名称列表。
     * @param maxNames 摘要中最多直接列出的应用名称数量，默认 `3`。
     * @return 适合通知栏展示的精简摘要文本。
     */
    fun buildFailureSummaryText(failedNames: List<String>, maxNames: Int = 3): String {
        val cleaned = failedNames
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (cleaned.isEmpty()) return ""
        val limit = maxNames.coerceAtLeast(1)
        return if (cleaned.size <= limit) {
            "失败：${cleaned.joinToString("、")}"
        } else {
            "失败：${cleaned.take(limit).joinToString("、")} 等 ${cleaned.size} 个应用"
        }
    }

    /**
     * 将当前运行/刚结束的 `ActiveBackupState.failedPackages` 映射为完整的 [BackupFailureRecord] 列表。
     *
     * 匹配优先级：
     * 1. 若 [persistedFailures] 中存在相同 `appKey` 的记录（优先取时间最新者），则复用其准确时间、空间标签与批次信息；
     * 2. 否则回退使用 [knownAppNames] / [knownApps] 中的元数据或解析 `userId:packageName` 格式的 `appKey`。
     *
     * @param failedPackages 失败应用 `appKey` 到失败原因的映射。
     * @param knownApps 已知应用唯一键到 [AppItem] 的映射。
     * @param knownLabels 已知任务唯一键到可读名称的映射（如扩展数据队列项 `"0:ext.photos" -> "相册照片"`）。
     * @param persistedFailures 已持久化的历史失败记录（通常按时间倒序）。
     * @param backupMode 当前备份模式（兜底记录使用）。
     * @param fallbackTimestampMs 无持久化记录时的兜底时间戳（毫秒）。
     * @return 按时间倒序、再按应用名称升序排列的可展示失败记录列表。
     */
    fun mapActiveFailuresToRecords(
        failedPackages: Map<String, String>,
        knownApps: Map<String, AppItem> = emptyMap(),
        knownLabels: Map<String, String> = emptyMap(),
        persistedFailures: List<BackupFailureRecord> = emptyList(),
        backupMode: BackupMode = BackupMode.NON_ROOT,
        fallbackTimestampMs: Long = 0L
    ): List<BackupFailureRecord> {
        if (failedPackages.isEmpty()) return emptyList()

        // 按 appKey 索引最新一条持久化失败记录，确保时间、空间标签与批次名准确一致。
        val latestByAppKey = LinkedHashMap<String, BackupFailureRecord>()
        for (record in persistedFailures.sortedByDescending { it.createdAtEpochMs }) {
            latestByAppKey.putIfAbsent(record.appKey, record)
        }

        return failedPackages.entries.map { (appKey, rawReason) ->
            val sanitizedReason = sanitizeFailureReason(rawReason)
            val persisted = latestByAppKey[appKey]
            val app = knownApps[appKey]
            val parsedUserId = appKey.substringBefore(':', "0").toIntOrNull() ?: 0
            val parsedPackage = appKey.substringAfter(':', appKey)
            val resolvedPackage = persisted?.packageName?.takeIf { it.isNotBlank() }
                ?: app?.packageName?.takeIf { it.isNotBlank() }
                ?: parsedPackage
            val resolvedName = persisted?.appName?.takeIf { it.isNotBlank() }
                ?: app?.appName?.takeIf { it.isNotBlank() }
                ?: knownLabels[appKey]?.takeIf { it.isNotBlank() }
                ?: resolvedPackage
            val resolvedUserLabel = persisted?.userLabel?.takeIf { it.isNotBlank() }
                ?: app?.userLabel?.takeIf { it.isNotBlank() }
                ?: if (parsedUserId == 0) "主空间" else "分身 #$parsedUserId"

            BackupFailureRecord(
                appKey = appKey,
                packageName = resolvedPackage,
                appName = resolvedName,
                userId = persisted?.userId ?: app?.userId ?: parsedUserId,
                userLabel = resolvedUserLabel,
                sessionId = persisted?.sessionId.orEmpty(),
                sessionLabel = persisted?.sessionLabel.orEmpty(),
                createdAtEpochMs = persisted?.createdAtEpochMs?.takeIf { it > 0L } ?: fallbackTimestampMs,
                backupMode = persisted?.backupMode ?: backupMode,
                reason = sanitizedReason,
                possibleCause = persisted?.possibleCause?.takeIf { it.isNotBlank() }
                    ?: possibleCauseForReason(sanitizedReason)
            )
        }.sortedWith(
            compareByDescending<BackupFailureRecord> { it.createdAtEpochMs }
                .thenBy { it.appName }
        )
    }

    /**
     * 生成可复制分享或排查的纯文本失败明细报告。
     *
     * @param title 报告标题（例如批次名称或 `"当前批次失败明细"`）。
     * @param failures 待导出的失败记录列表。
     * @return 结构化、已脱敏的简体中文纯文本报告。
     */
    fun formatFailureClipboardText(
        title: String,
        failures: List<BackupFailureRecord>
    ): String {
        if (failures.isEmpty()) return "$title\n暂无失败记录"
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        return buildString {
            appendLine("$title（共 ${failures.size} 项失败）")
            failures.forEachIndexed { index, failure ->
                appendLine()
                append("${index + 1}. ${failure.appName}")
                if (failure.packageName.isNotBlank()) {
                    append("（${failure.packageName}）")
                }
                if (failure.userLabel.isNotBlank()) {
                    append(" · ${failure.userLabel}")
                }
                appendLine()
                if (failure.createdAtEpochMs > 0L) {
                    appendLine("   时间：${formatter.format(Date(failure.createdAtEpochMs))}")
                }
                appendLine("   失败原因：${sanitizeFailureReason(failure.reason)}")
                if (failure.possibleCause.isNotBlank()) {
                    appendLine("   可能原因：${failure.possibleCause}")
                }
            }
        }.trimEnd()
    }
}
