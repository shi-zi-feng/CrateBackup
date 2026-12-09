package io.cratebackup.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.CompressionLevel
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

/**
 * 全局备份偏好设置 DataStore 扩展属性，持久化于应用私有 `cratebackup_settings.preferences_pb`。
 */
private val Context.crateBackupDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "cratebackup_settings"
)

/**
 * 负责 [BackupSettings] 的持久化读写与默认值解析。
 *
 * 所有字符串编解码均显式采用 `Charsets.UTF_8`；默认加密口令使用 Base64（UTF-8 字节）存储
 * 且严禁在任何日志中输出明文口令。
 *
 * @property context 应用上下文，用于访问 DataStore 与解析默认备份存储目录。
 */
class SettingsRepository(private val context: Context) {

    /**
     * 备份配置的响应式数据流。发生底层 I/O 读取异常时降级为空配置并回落到默认值。
     */
    val settingsFlow: Flow<BackupSettings> = context.crateBackupDataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs -> mapPreferencesToSettings(prefs) }

    /**
     * 计算应用默认的本地归档输出目录绝对路径，并确保该目录可创建。
     *
     * @return 默认本地备份目录的绝对路径。
     */
    fun defaultBackupDirPath(): String {
        val baseDir = context.getExternalFilesDir("CrateBackups")
            ?: File(context.filesDir, "CrateBackups")
        if (!baseDir.exists()) {
            baseDir.mkdirs()
        }
        return baseDir.absolutePath
    }

    /**
     * 完成首次启动引导（OOBE），持久化用户选择的模式与可选备份目录。
     *
     * @param mode 用户选定的备份模式（Root 或无 Root）。
     * @param customDirPath 可选自定义本地路径；为空时保留默认路径。
     * @param treeUri 可选 SAF 目录树 URI 字符串。
     */
    suspend fun completeOobe(
        mode: BackupMode,
        customDirPath: String?,
        treeUri: String?
    ) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_OOBE_COMPLETED] = true
            prefs[KEY_BACKUP_MODE] = mode.name
            if (!customDirPath.isNullOrBlank()) {
                prefs[KEY_BACKUP_DIR_PATH] = customDirPath.trim()
            } else if (prefs[KEY_BACKUP_DIR_PATH].isNullOrBlank()) {
                prefs[KEY_BACKUP_DIR_PATH] = defaultBackupDirPath()
            }
            if (!treeUri.isNullOrBlank()) {
                prefs[KEY_BACKUP_DIR_TREE_URI] = treeUri
            } else {
                prefs.remove(KEY_BACKUP_DIR_TREE_URI)
            }
        }
    }

    /**
     * 更新备份模式（Root / 无 Root）。设置页可随时切换。
     *
     * @param mode 新的备份模式。
     */
    suspend fun updateBackupMode(mode: BackupMode) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_BACKUP_MODE] = mode.name
        }
    }

    /**
     * 更新 Zstandard 压缩档位。
     *
     * @param level 新的压缩档位。
     */
    suspend fun updateCompressionLevel(level: CompressionLevel) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_COMPRESSION_LEVEL] = level.name
        }
    }

    /**
     * 更新归档加密开关与默认口令。
     *
     * @param enabled 是否启用 ChaCha20-Poly1305 加密。
     * @param passphrase 默认口令；采用显式 UTF-8 Base64 编码保存，空串时清除保存的口令。
     */
    suspend fun updateEncryption(enabled: Boolean, passphrase: String) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_ENCRYPTION_ENABLED] = enabled
            if (passphrase.isEmpty()) {
                prefs.remove(KEY_DEFAULT_PASSPHRASE_B64)
            } else {
                val encoded = Base64.getEncoder()
                    .encodeToString(passphrase.toByteArray(Charsets.UTF_8))
                prefs[KEY_DEFAULT_PASSPHRASE_B64] = encoded
            }
        }
    }

    /**
     * 更新应用扫描列表是否显示系统应用。
     *
     * @param include `true` 表示包含系统预装应用。
     */
    suspend fun updateIncludeSystemApps(include: Boolean) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_INCLUDE_SYSTEM_APPS] = include
        }
    }

    /**
     * 更新本地归档目录路径及可选 SAF 目录树 URI。
     *
     * @param dirPath 本地输出目录路径；若为空白则回退到默认目录。
     * @param treeUri 可选 SAF 目录树 URI；为 `null` 时移除 SAF 镜像配置。
     */
    suspend fun updateBackupDirectory(dirPath: String, treeUri: String?) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_BACKUP_DIR_PATH] = dirPath.trim().ifBlank { defaultBackupDirPath() }
            if (treeUri.isNullOrBlank()) {
                prefs.remove(KEY_BACKUP_DIR_TREE_URI)
            } else {
                prefs[KEY_BACKUP_DIR_TREE_URI] = treeUri
            }
        }
    }

    /**
     * 将 DataStore [Preferences] 映射为不可变的领域配置模型 [BackupSettings]。
     *
     * @param prefs 原始偏好键值对。
     * @return 解析后的 [BackupSettings]。
     */
    private fun mapPreferencesToSettings(prefs: Preferences): BackupSettings {
        val mode = runCatching {
            BackupMode.valueOf(prefs[KEY_BACKUP_MODE] ?: BackupMode.NON_ROOT.name)
        }.getOrDefault(BackupMode.NON_ROOT)

        val compressionLevel = runCatching {
            CompressionLevel.valueOf(
                prefs[KEY_COMPRESSION_LEVEL] ?: CompressionLevel.BALANCED.name
            )
        }.getOrDefault(CompressionLevel.BALANCED)

        val backupDirPath = prefs[KEY_BACKUP_DIR_PATH]
            ?.takeIf { it.isNotBlank() }
            ?: defaultBackupDirPath()

        val decodedPassphrase = prefs[KEY_DEFAULT_PASSPHRASE_B64]
            ?.let { encoded ->
                runCatching {
                    String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)
                }.getOrDefault("")
            }
            .orEmpty()

        return BackupSettings(
            oobeCompleted = prefs[KEY_OOBE_COMPLETED] ?: false,
            mode = mode,
            backupDirPath = backupDirPath,
            backupDirTreeUri = prefs[KEY_BACKUP_DIR_TREE_URI],
            compressionLevel = compressionLevel,
            encryptionEnabled = prefs[KEY_ENCRYPTION_ENABLED] ?: false,
            defaultPassphrase = decodedPassphrase,
            includeSystemApps = prefs[KEY_INCLUDE_SYSTEM_APPS] ?: false
        )
    }

    companion object {
        private val KEY_OOBE_COMPLETED = booleanPreferencesKey("oobe_completed")
        private val KEY_BACKUP_MODE = stringPreferencesKey("backup_mode")
        private val KEY_BACKUP_DIR_PATH = stringPreferencesKey("backup_dir_path")
        private val KEY_BACKUP_DIR_TREE_URI = stringPreferencesKey("backup_dir_tree_uri")
        private val KEY_COMPRESSION_LEVEL = stringPreferencesKey("compression_level")
        private val KEY_ENCRYPTION_ENABLED = booleanPreferencesKey("encryption_enabled")
        private val KEY_DEFAULT_PASSPHRASE_B64 = stringPreferencesKey("default_passphrase_b64")
        private val KEY_INCLUDE_SYSTEM_APPS = booleanPreferencesKey("include_system_apps")
    }
}
