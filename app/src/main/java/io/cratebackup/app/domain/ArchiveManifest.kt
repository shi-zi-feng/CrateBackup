package io.cratebackup.app.domain

import org.json.JSONArray
import org.json.JSONObject

/**
 * 写入归档包内 `manifest.json` 的结构化清单模型。
 *
 * 用于在还原与跨设备导入时准确识别应用包名、版本、所属用户空间、系统应用标记、
 * CE/DE 私有数据布局以及登录态恢复所需的运行时权限与可选明文 SSAID。
 *
 * @property schemaVersion 清单结构版本号，当前固定为 `2`。
 * @property packageName 应用包名。
 * @property appName 应用显示名称。
 * @property versionName 应用版本名。
 * @property versionCode 应用数字版本号。
 * @property backupMode 备份模式（Root 或无 Root）。
 * @property compressionLevel 压缩档位。
 * @property encrypted 是否启用加密。
 * @property createdAtEpochMs 归档创建时间戳（毫秒）。
 * @property apkEntryNames 包内 `apks/` 目录下的 APK 文件名列表。
 * @property includesPrivateData 是否包含 `/data/user/<uid>/<pkg>`（CE）私有数据。
 * @property includesDeviceEncryptedData 是否包含 `/data/user_de/<uid>/<pkg>`（DE）私有数据。
 * @property includesExternalData 是否包含外部 `Android/{data,obb,media}/<pkg>` 数据。
 * @property userId 应用所属 Android 多用户 ID（主空间为 `0`，分身/工作空间为非零值）。
 * @property userLabel 空间显示标签（如 `"主空间"`、`"分身 #999"`）。
 * @property isSystemApp 是否为系统预装应用。
 * @property preservesLoginMeta 是否采集并封存了登录态元信息。
 * @property grantedPermissions 备份时该应用在目标用户空间已授予的运行时权限列表。
 * @property ssaid 若系统 `settings_ssaid.xml` 为可读明文 XML 时记录的该应用 SSAID（Android 12+ ABX 二进制格式下为空，避免破坏系统文件）。
 * @property includesApk 归档中是否包含应用本体 APK（仅数据备份时为 `false`，还原时将跳过 APK 安装步骤）。
 * @property sessionId 生成该归档的备份批次 ID，用于跨设备导入后恢复同批归档的分组；旧归档可能为空。
 * @property sessionLabel 生成该归档的备份批次标题，供跨设备导入后显示；旧归档可能为空。
 */
data class ArchiveManifest(
    val schemaVersion: Int = 2,
    val packageName: String,
    val appName: String,
    val versionName: String,
    val versionCode: Long,
    val backupMode: BackupMode,
    val compressionLevel: CompressionLevel,
    val encrypted: Boolean,
    val createdAtEpochMs: Long,
    val apkEntryNames: List<String>,
    val includesPrivateData: Boolean,
    val includesDeviceEncryptedData: Boolean = false,
    val includesExternalData: Boolean = false,
    val userId: Int = 0,
    val userLabel: String = "主空间",
    val isSystemApp: Boolean = false,
    val preservesLoginMeta: Boolean = false,
    val grantedPermissions: List<String> = emptyList(),
    val ssaid: String? = null,
    val includesApk: Boolean = true,
    val sessionId: String = "",
    val sessionLabel: String = ""
) {

    /**
     * 将当前清单对象序列化为规范的 UTF-8 JSON 字符串，并在存在时携带可移植的批次分组信息。
     *
     * @return 序列化后的 JSON 文本。
     */
    fun toJsonString(): String {
        val obj = JSONObject()
        obj.put("schemaVersion", schemaVersion)
        obj.put("packageName", packageName)
        obj.put("appName", appName)
        obj.put("versionName", versionName)
        obj.put("versionCode", versionCode)
        obj.put("backupMode", backupMode.name)
        obj.put("compressionLevel", compressionLevel.name)
        obj.put("encrypted", encrypted)
        obj.put("createdAtEpochMs", createdAtEpochMs)
        val apksArray = JSONArray()
        apkEntryNames.forEach { apksArray.put(it) }
        obj.put("apkEntryNames", apksArray)
        obj.put("includesPrivateData", includesPrivateData)
        obj.put("includesDeviceEncryptedData", includesDeviceEncryptedData)
        obj.put("includesExternalData", includesExternalData)
        obj.put("includesApk", includesApk)
        obj.put("userId", userId)
        obj.put("userLabel", userLabel)
        if (sessionId.isNotBlank()) {
            obj.put("sessionId", sessionId)
        }
        if (sessionLabel.isNotBlank()) {
            obj.put("sessionLabel", sessionLabel)
        }
        obj.put("isSystemApp", isSystemApp)
        obj.put("preservesLoginMeta", preservesLoginMeta)
        val permsArray = JSONArray()
        grantedPermissions.forEach { permsArray.put(it) }
        obj.put("grantedPermissions", permsArray)
        if (!ssaid.isNullOrBlank()) {
            obj.put("ssaid", ssaid)
        }
        return obj.toString(2)
    }

    companion object {

        /**
         * 从 JSON 字符串反序列化 [ArchiveManifest]（向下兼容 schemaVersion = 1 及缺少批次字段的旧清单）。
         *
         * @param rawJson 待解析的 JSON 文本。
         * @return 解析成功返回 [ArchiveManifest]，可选批次字段缺失时回落为空串；结构损坏或缺少包名时返回 `null`。
         */
        fun fromJsonString(rawJson: String): ArchiveManifest? {
            return try {
                val obj = JSONObject(rawJson)
                val packageName = obj.optString("packageName", "")
                if (packageName.isBlank()) return null

                val mode = runCatching {
                    BackupMode.valueOf(obj.optString("backupMode", BackupMode.NON_ROOT.name))
                }.getOrDefault(BackupMode.NON_ROOT)

                val level = runCatching {
                    CompressionLevel.valueOf(
                        obj.optString("compressionLevel", CompressionLevel.BALANCED.name)
                    )
                }.getOrDefault(CompressionLevel.BALANCED)

                val apkNames = parseStringArray(obj.optJSONArray("apkEntryNames"))
                val grantedPerms = parseStringArray(obj.optJSONArray("grantedPermissions"))
                val ssaid = if (obj.has("ssaid") && !obj.isNull("ssaid")) {
                    obj.optString("ssaid", "").takeIf { it.isNotBlank() }
                } else {
                    null
                }

                ArchiveManifest(
                    schemaVersion = obj.optInt("schemaVersion", 1),
                    packageName = packageName,
                    appName = obj.optString("appName", packageName),
                    versionName = obj.optString("versionName", "1.0"),
                    versionCode = obj.optLong("versionCode", 0L),
                    backupMode = mode,
                    compressionLevel = level,
                    encrypted = obj.optBoolean("encrypted", false),
                    createdAtEpochMs = obj.optLong("createdAtEpochMs", 0L),
                    apkEntryNames = apkNames,
                    includesPrivateData = obj.optBoolean("includesPrivateData", false),
                    includesDeviceEncryptedData = obj.optBoolean("includesDeviceEncryptedData", false),
                    includesExternalData = obj.optBoolean("includesExternalData", false),
                    userId = obj.optInt("userId", 0),
                    userLabel = obj.optString("userLabel", "主空间").ifBlank { "主空间" },
                    isSystemApp = obj.optBoolean("isSystemApp", false),
                    preservesLoginMeta = obj.optBoolean("preservesLoginMeta", false),
                    grantedPermissions = grantedPerms,
                    ssaid = ssaid,
                    includesApk = obj.optBoolean("includesApk", true),
                    sessionId = sanitizeBatchMeta(obj.optString("sessionId", ""), maxLength = 128),
                    sessionLabel = sanitizeBatchMeta(obj.optString("sessionLabel", ""), maxLength = 96)
                )
            } catch (_: Exception) {
                null
            }
        }

        /**
         * 清洗跨设备导入清单中的批次元数据，剔除控制字符并限制长度以防异常归档破坏 UI 或索引。
         *
         * @param value 原始批次标识或标题。
         * @param maxLength 允许的最大字符长度。
         * @return 清洗并截断后的安全文本。
         */
        private fun sanitizeBatchMeta(value: String, maxLength: Int): String =
            value.replace(Regex("[\\p{Cntrl}]"), " ")
                .trim()
                .take(maxLength)

        /**
         * 将可空 [JSONArray] 过滤解析为非空字符串列表。
         *
         * @param array 原始 JSON 数组。
         * @return 非空白字符串列表。
         */
        private fun parseStringArray(array: JSONArray?): List<String> {
            if (array == null) return emptyList()
            return buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val value = array.optString(i, "")
                    if (value.isNotBlank()) add(value)
                }
            }
        }
    }
}
