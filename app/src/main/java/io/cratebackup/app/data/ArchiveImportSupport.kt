package io.cratebackup.app.data

import io.cratebackup.app.domain.ArchiveManifest
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.nativebridge.NativeVerifyArchiveResult
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 为接收或下载得到的 `.cbak` 文件构造稳定的归档目录记录，不执行文件写入。
 *
 * @see createRecord
 */
internal object ArchiveImportSupport {

    /** 解析本应用生成的归档文件名，以便缺少清单时恢复包名、版本与用户编号。 */
    private val generatedName = Regex(
        "^(?:u(?<userId>\\d+)_)?(?<packageName>.+)_v(?<versionName>.+)_(?<timestamp>\\d{8}_\\d{6})\\.cbak$",
        RegexOption.IGNORE_CASE
    )

    /**
     * 根据归档文件与原生校验结果生成可持久化的目录记录。
     * 若清单包含批次字段则沿用原批次以恢复跨设备归组，并从扩展归档的保留标记恢复照片、视频等数据类型。
     * 旧清单继续按单个归档建立导入批次。
     * 方法会读取文件属性但不修改文件；只有校验成功或明确的口令认证失败才允许登记。
     *
     * @param file 待导入的归档文件。
     * @param verification 原生归档校验结果。
     * @return 可登记的记录；非 `.cbak` 文件或其他校验失败时返回 `null`。
     */
    fun createRecord(file: File, verification: NativeVerifyArchiveResult): ArchiveRecord? {
        if (!file.isFile || !file.extension.equals("cbak", ignoreCase = true)) return null

        val canonicalPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val stableId = UUID.nameUUIDFromBytes(canonicalPath.toByteArray(Charsets.UTF_8)).toString()
        val id = "import_$stableId"
        val manifest = verification.manifestJson?.let(ArchiveManifest::fromJsonString)
        val filename = parseGeneratedName(file.name)
        val createdAt = manifest?.createdAtEpochMs?.takeIf { it > 0L }
            ?: filename?.createdAtEpochMs?.takeIf { it > 0L }
            ?: file.lastModified().takeIf { it > 0L }
            ?: System.currentTimeMillis()
        val packageName = manifest?.packageName
            ?: filename?.packageName
            ?: "transferred.${stableId.take(8)}"
        val appName = manifest?.appName?.takeIf { it.isNotBlank() }
            ?: filename?.packageName
            ?: "待识别的传输归档"
        val versionName = manifest?.versionName?.takeIf { it.isNotBlank() }
            ?: filename?.versionName
            ?: "未知"
        val userLabel = manifest?.userLabel
            ?: (filename?.userId?.takeIf { it != 0 }?.let { "用户 #$it" } ?: "主空间")
        val includesApk = manifest?.includesApk ?: true
        val extendedDataType = inferExtendedDataType(
            packageName = packageName,
            appName = appName,
            versionName = versionName,
            userLabel = userLabel,
            includesApk = includesApk
        )
        val importedSessionId = manifest?.sessionId?.takeIf { it.isNotBlank() }
            ?: "import_$stableId"
        val sessionLabel = manifest?.sessionLabel?.takeIf { it.isNotBlank() }
            ?: "导入归档 · ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(createdAt))}"
        val authFailure = verification.error?.contains("Authentication failed", ignoreCase = true) == true
        if ((!verification.ok || !verification.valid) && !authFailure) return null

        return ArchiveRecord(
            id = id,
            packageName = packageName,
            appName = appName,
            versionName = versionName,
            backupMode = manifest?.backupMode ?: BackupMode.NON_ROOT,
            archivePath = canonicalPath,
            archiveSizeBytes = file.length(),
            blake3Hash = verification.actualBlake3,
            encrypted = manifest?.encrypted ?: (verification.encrypted || authFailure),
            createdAtEpochMs = createdAt,
            compressionLevel = manifest?.compressionLevel ?: CompressionLevel.BALANCED,
            verifiedState = if (verification.ok && verification.valid) VerifyState.VALID else VerifyState.UNKNOWN,
            userId = manifest?.userId ?: filename?.userId ?: 0,
            userLabel = userLabel,
            isSystemApp = manifest?.isSystemApp ?: false,
            includesPrivateData = manifest?.let { it.includesPrivateData || it.includesDeviceEncryptedData } ?: false,
            preservesLoginMeta = manifest?.preservesLoginMeta ?: false,
            sessionId = importedSessionId,
            sessionLabel = sessionLabel,
            includesApk = includesApk,
            isExtendedData = extendedDataType != null,
            extendedDataType = extendedDataType
        )
    }

    /**
     * 从本应用扩展归档的保留元信息恢复其扩展数据类型。
     * 仅接受 `ext.<类型>` 包名、扩展归档版本标签、扩展空间标签和无 APK 标记同时匹配的记录，避免误分类同名普通应用。
     *
     * @param packageName 归档清单或文件名解析出的合成包名。
     * @param appName 归档清单记录的扩展数据中文名称。
     * @param versionName 归档清单记录的版本名称。
     * @param userLabel 归档清单记录的空间标签。
     * @param includesApk 归档是否包含应用 APK。
     * @return 匹配的扩展数据类型；不满足扩展归档标记时返回 `null`。
     */
    internal fun inferExtendedDataType(
        packageName: String,
        appName: String,
        versionName: String,
        userLabel: String,
        includesApk: Boolean
    ): ExtendedDataType? {
        if (versionName != "扩展数据" || userLabel != "扩展数据" || includesApk) return null
        if (!packageName.startsWith("ext.")) return null
        val typeName = packageName.removePrefix("ext.")
        val type = ExtendedDataType.fromSerializedNameOrNull(typeName) ?: return null
        return type.takeIf { it.label == appName }
    }

    /**
     * 从本应用归档文件名提取用户、包名、版本和创建时间。
     *
     * @param name 归档文件名，不含目录路径。
     * @return 文件名符合约定时返回解析结果，否则返回 `null`。
     */
    private fun parseGeneratedName(name: String): ImportedArchiveName? {
        val match = generatedName.matchEntire(name) ?: return null
        val timestamp = runCatching {
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply { isLenient = false }
                .parse(match.groups["timestamp"]!!.value)?.time
        }.getOrNull() ?: 0L

        return ImportedArchiveName(
            userId = match.groups["userId"]?.value?.toIntOrNull() ?: 0,
            packageName = match.groups["packageName"]!!.value,
            versionName = match.groups["versionName"]!!.value,
            createdAtEpochMs = timestamp
        )
    }

    /** 保存从归档文件名恢复的轻量元数据，不包含归档正文。 */
    private data class ImportedArchiveName(
        /** 多用户或分身空间编号；主空间为 0。 */
        val userId: Int,
        /** 应用包名。 */
        val packageName: String,
        /** 应用版本名。 */
        val versionName: String,
        /** 文件名中编码的创建时间；无法解析时为 0。 */
        val createdAtEpochMs: Long
    )
}
