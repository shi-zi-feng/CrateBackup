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

    /** SAF 外部目录树归档在应用私有 `filesDir` 下的缓存目录名。 */
    internal const val SAF_CACHE_DIR_NAME = "saf_archive_cache"

    /** 解析本应用生成的归档文件名，以便缺少清单时恢复包名、版本与用户编号。 */
    private val generatedName = Regex(
        "^(?:u(?<userId>\\d+)_)?(?<packageName>.+)_v(?<versionName>.+)_(?<timestamp>\\d{8}_\\d{6})\\.cbak$",
        RegexOption.IGNORE_CASE
    )

    /**
     * 根据归档文件与原生校验结果生成可持久化的目录记录。
     * 若清单包含批次字段则沿用原批次以恢复跨设备归组，并从扩展归档的保留标记恢复照片、视频等数据类型。
     * 旧清单继续按单个归档建立导入批次。
     * 方法会读取文件属性但不修改文件；只有完整校验通过或明确的口令认证失败才允许登记。
     * 认证失败、存在错误信息、仅含摘要而未通过完整校验或加密归档未能解密清单时，
     * 均沿用 [VerifyState.UNKNOWN] 表示待校验，绝不误标为已校验完好。
     *
     * @param file 待导入的归档文件。
     * @param verification 原生归档校验结果。
     * @param rootFileSize 由 Root 枚举并校验的普通文件大小，普通应用可能无法读取其属性。
     * @return 可登记的记录；非 `.cbak` 文件或读取/格式校验失败时返回 `null`。
     */
    fun createRecord(file: File, verification: NativeVerifyArchiveResult, rootFileSize: Long? = null): ArchiveRecord? {
        if ((rootFileSize == null && !file.isFile) || !file.extension.equals("cbak", ignoreCase = true)) return null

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
        val authFailure = isAuthenticationFailure(verification.error)
        if ((!verification.ok || !verification.valid) && !authFailure) return null

        val encrypted = manifest?.encrypted ?: (verification.encrypted || authFailure)
        val verifiedState = resolveImportedVerifyState(
            verification = verification,
            manifest = manifest,
            encrypted = encrypted,
            authFailure = authFailure
        )

        return ArchiveRecord(
            id = id,
            packageName = packageName,
            appName = appName,
            versionName = versionName,
            backupMode = manifest?.backupMode ?: BackupMode.NON_ROOT,
            archivePath = canonicalPath,
            archiveSizeBytes = rootFileSize ?: file.length(),
            blake3Hash = verification.actualBlake3,
            encrypted = encrypted,
            createdAtEpochMs = createdAt,
            compressionLevel = manifest?.compressionLevel ?: CompressionLevel.BALANCED,
            verifiedState = verifiedState,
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
     * 判断原生校验错误文本是否表示加密口令认证失败。
     *
     * @param error 原生校验器返回的可选错误说明。
     * @return 命中认证失败特征时返回 `true`。
     */
    internal fun isAuthenticationFailure(error: String?): Boolean {
        if (error.isNullOrBlank()) return false
        return error.contains("Authentication failed", ignoreCase = true) ||
            error.contains("认证失败", ignoreCase = true) ||
            error.contains("认证未通过", ignoreCase = true)
    }

    /**
     * 依据原生校验结果与清单解密情况判定导入记录的初始校验状态。
     *
     * 仅在校验完整通过、无错误文本，且加密归档已成功解出清单时才记为 [VerifyState.VALID]；
     * 其余场景（认证失败、仅有外层摘要、读取或跳过异常）一律返回 [VerifyState.UNKNOWN] 表示待校验。
     *
     * @param verification 原生归档校验结果。
     * @param manifest 解析得到的归档清单，未解出时为 `null`。
     * @param encrypted 归档是否标记为加密包。
     * @param authFailure 本次校验是否发生口令认证失败。
     * @return 可安全持久化的 [VerifyState]。
     */
    internal fun resolveImportedVerifyState(
        verification: NativeVerifyArchiveResult,
        manifest: ArchiveManifest?,
        encrypted: Boolean,
        authFailure: Boolean
    ): VerifyState {
        val fullyVerified = verification.ok &&
            verification.valid &&
            !authFailure &&
            verification.error.isNullOrBlank() &&
            (!encrypted || manifest != null)
        return if (fullyVerified) VerifyState.VALID else VerifyState.UNKNOWN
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
     * 判断给定归档路径是否位于应用私有 SAF 缓存目录 (`saf_archive_cache`) 下。
     *
     * @param path 待检测的文件路径。
     * @return 路径规范化后位于 `saf_archive_cache` 目录片段内时返回 `true`。
     */
    internal fun isSafCachePath(path: String): Boolean {
        val normalized = path.replace('\\', '/')
        return normalized.contains("/$SAF_CACHE_DIR_NAME/") ||
            normalized.startsWith("$SAF_CACHE_DIR_NAME/")
    }

    /**
     * 判断待检测的 SAF 归档（文件名与字节数）是否已由现有有效记录覆盖。
     *
     * 仅在文件名一致且文件大小大于 0 且相等时视为命中，避免误跳过不同批次或未知长度的归档。
     *
     * @param fileName SAF 文档或本地文件的文件名（不含目录路径）。
     * @param fileSizeBytes 文件字节长度；非正数时不作为去重依据。
     * @param existingRecords 当前索引中已存在的归档记录列表。
     * @param preferNonSafCache 为 `true` 时仅将非 SAF 缓存记录视作已覆盖来源。
     * @return 已存在逻辑匹配的归档记录时返回 `true`。
     */
    internal fun matchesExistingRecord(
        fileName: String,
        fileSizeBytes: Long,
        existingRecords: List<ArchiveRecord>,
        preferNonSafCache: Boolean = true
    ): Boolean {
        if (fileName.isBlank() || fileSizeBytes <= 0L) return false
        return existingRecords.any { record ->
            if (preferNonSafCache && isSafCachePath(record.archivePath)) return@any false
            val existingName = extractFileName(record.archivePath)
            existingName.equals(fileName, ignoreCase = true) &&
                record.archiveSizeBytes == fileSizeBytes
        }
    }

    /**
     * 判断两条归档记录是否指向同一份物理备份（如本地主归档与其 SAF 镜像缓存副本）。
     *
     * 判定优先级：规范路径相同 -> 非空 BLAKE3 摘要相同 -> 文件名与正数体积相同 -> 同包名/用户/创建时间/正数体积相同。
     *
     * @param first 第一条归档记录。
     * @param second 第二条归档记录。
     * @return 两条记录表示同一份备份归档时返回 `true`。
     */
    internal fun isLogicalDuplicate(first: ArchiveRecord, second: ArchiveRecord): Boolean {
        val firstCanonical = canonicalPathOrRaw(first.archivePath)
        val secondCanonical = canonicalPathOrRaw(second.archivePath)
        if (firstCanonical == secondCanonical) return true

        val firstHash = first.blake3Hash.trim()
        val secondHash = second.blake3Hash.trim()
        if (firstHash.isNotEmpty() && secondHash.isNotEmpty() && firstHash.equals(secondHash, ignoreCase = true)) {
            return true
        }

        val firstName = extractFileName(first.archivePath)
        val secondName = extractFileName(second.archivePath)
        val samePositiveSize = first.archiveSizeBytes > 0L && first.archiveSizeBytes == second.archiveSizeBytes
        if (samePositiveSize && firstName.isNotBlank() && firstName.equals(secondName, ignoreCase = true)) {
            return true
        }

        return samePositiveSize &&
            first.createdAtEpochMs > 0L &&
            first.createdAtEpochMs == second.createdAtEpochMs &&
            first.userId == second.userId &&
            first.packageName == second.packageName
    }

    /**
     * 对归档记录列表执行逻辑去重，清除历史版本因 SAF 镜像重复导入产生的双份条目。
     *
     * 保留优先级（高到低）：
     * 1. 本地/Root 主归档优先于 `saf_archive_cache` 镜像副本；
     * 2. 校验状态 `VALID` 优先于 `UNKNOWN` / `VERIFYING` 优先于 `CORRUPTED`；
     * 3. 原始备份记录（非 `import_` 前缀）优先于自动导入记录；
     * 4. 更新的创建时间与存在的备注/锁定标记会被合并保留到胜出记录中。
     *
     * @param records 原始归档记录列表。
     * @return 去重结果：第一个元素为保留的记录列表（按创建时间倒序），第二个元素为被移除的重复记录 ID 集合。
     */
    internal fun deduplicateRecords(records: List<ArchiveRecord>): Pair<List<ArchiveRecord>, Set<String>> {
        if (records.size <= 1) return records.sortedByDescending { it.createdAtEpochMs } to emptySet()
        val winners = ArrayList<ArchiveRecord>(records.size)
        val removedIds = LinkedHashSet<String>()

        for (candidate in records) {
            val matchIndex = winners.indexOfFirst { existing -> isLogicalDuplicate(existing, candidate) }
            if (matchIndex < 0) {
                winners.add(candidate)
            } else {
                val existing = winners[matchIndex]
                val existingWins = compareRecordPriority(existing, candidate) >= 0
                val winner = if (existingWins) existing else candidate
                val loser = if (existingWins) candidate else existing
                // 合并用户标注与防误删锁定状态，避免清理重复记录时丢失元数据。
                winners[matchIndex] = winner.copy(
                    note = winner.note.ifBlank { loser.note },
                    isLocked = winner.isLocked || loser.isLocked
                )
                removedIds.add(loser.id)
            }
        }
        return winners.sortedByDescending { it.createdAtEpochMs } to removedIds
    }

    /**
     * 比较两条逻辑重复归档记录的保留优先级。
     *
     * @param first 第一条记录。
     * @param second 第二条记录。
     * @return 正数表示 [first] 更优，负数表示 [second] 更优，0 表示优先级相同。
     */
    internal fun compareRecordPriority(first: ArchiveRecord, second: ArchiveRecord): Int {
        // 1. 非 SAF 缓存主路径优先于 saf_archive_cache 镜像副本。
        val firstPrimary = if (!isSafCachePath(first.archivePath)) 1 else 0
        val secondPrimary = if (!isSafCachePath(second.archivePath)) 1 else 0
        if (firstPrimary != secondPrimary) return firstPrimary - secondPrimary

        // 2. 校验状态更健康的记录优先，避免损坏副本覆盖完好主记录。
        val stateDiff = verifyStateRank(first.verifiedState) - verifyStateRank(second.verifiedState)
        if (stateDiff != 0) return stateDiff

        // 3. 原始备份记录拥有更完整的增量/CDC/图标网格元数据，优先于 import_ 记录。
        val firstOriginal = if (!first.id.startsWith("import_")) 1 else 0
        val secondOriginal = if (!second.id.startsWith("import_")) 1 else 0
        if (firstOriginal != secondOriginal) return firstOriginal - secondOriginal

        // 4. 非空 BLAKE3 摘要优先。
        val firstHasHash = if (first.blake3Hash.isNotBlank()) 1 else 0
        val secondHasHash = if (second.blake3Hash.isNotBlank()) 1 else 0
        return firstHasHash - secondHasHash
    }

    /**
     * 将校验状态映射为可比较的优先级分值。
     *
     * 瞬时态 `VERIFYING` 优先级低于稳定的 `UNKNOWN`，避免残留校验中记录在去重时压过正常待校验记录。
     *
     * @param state 归档校验状态。
     * @return 数值越大表示状态越可靠。
     */
    private fun verifyStateRank(state: VerifyState): Int = when (state) {
        VerifyState.VALID -> 3
        VerifyState.UNKNOWN -> 2
        VerifyState.VERIFYING -> 1
        VerifyState.CORRUPTED -> 0
    }

    /**
     * 提取路径中的纯文件名，兼容 POSIX 与 Windows 分隔符。
     *
     * @param path 原始文件绝对路径或相对路径。
     * @return 最后一个分隔符后的文件名。
     */
    private fun extractFileName(path: String): String =
        path.replace('\\', '/').substringAfterLast('/')

    /**
     * 返回规范化路径；解析失败时回退为原始路径字符串。
     *
     * @param path 原始文件路径。
     * @return 规范化后的路径文本。
     */
    private fun canonicalPathOrRaw(path: String): String =
        runCatching { File(path).canonicalPath }.getOrDefault(path)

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
