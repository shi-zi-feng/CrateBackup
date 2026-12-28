package io.cratebackup.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.CloudProtocol
import io.cratebackup.app.domain.CloudRemoteConfig
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.domain.PerformanceConfig
import io.cratebackup.app.domain.PerformanceMode
import io.cratebackup.app.domain.WorkshopConfig
import io.cratebackup.app.domain.WorkshopMode
import io.cratebackup.app.domain.FtpConfig
import io.cratebackup.app.domain.KeepAliveConfig
import io.cratebackup.app.domain.ScheduleBackupConfig
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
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
 * 所有字符串编解码均显式采用 `Charsets.UTF_8`；默认加密口令、FTP 密码与云端/NAS 密码均通过
 * [SecretCipher] 使用 Android Keystore AES-GCM 加密（`enc:v1:` 前缀）落盘，并透明兼容读取历史 Base64 值，
 * 严禁在任何日志中输出明文口令或密文。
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
     * 完成首次启动引导（OOBE），持久化用户选择的模式、可选主题风格与备份目录。
     *
     * @param mode 用户选定的备份模式（Root、Shizuku 或无 Root）。
     * @param customDirPath 可选自定义本地路径；为空时保留默认路径。
     * @param treeUri 可选 SAF 目录树 URI 字符串。
     * @param themeStyle 可选界面主题风格；非空时一并持久化。
     */
    suspend fun completeOobe(
        mode: BackupMode,
        customDirPath: String?,
        treeUri: String?,
        themeStyle: AppThemeStyle? = null
    ) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_OOBE_COMPLETED] = true
            prefs[KEY_BACKUP_MODE] = mode.name
            if (themeStyle != null) {
                prefs[KEY_THEME_STYLE] = themeStyle.name
            }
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
     * 更新界面主题风格（卡通纸箱工坊 / Material Design 3），支持 OOBE 与设置页实时切换。
     *
     * @param style 目标主题风格枚举。
     */
    suspend fun updateThemeStyle(style: AppThemeStyle) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_THEME_STYLE] = style.name
        }
    }

    /**
     * 更新增量备份开关（启用后使用 Rust BLAKE3 文件指纹差异打包）。
     *
     * @param enabled 是否启用增量备份。
     */
    suspend fun updateIncrementalEnabled(enabled: Boolean) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_INCREMENTAL_ENABLED] = enabled
        }
    }

    /**
     * 持久化远程 FTP 备份服务器配置；密码经 [SecretCipher]（Android Keystore AES-GCM）加密存储且绝不写入日志。
     *
     * @param config 新的 FTP 配置对象。
     */
    suspend fun updateFtpConfig(config: FtpConfig) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_FTP_HOST] = config.host.trim()
            prefs[KEY_FTP_PORT] = config.port.coerceIn(1, 65535)
            prefs[KEY_FTP_USERNAME] = config.username.trim()
            if (config.password.isEmpty()) {
                prefs.remove(KEY_FTP_PASSWORD_B64)
            } else {
                prefs[KEY_FTP_PASSWORD_B64] = SecretCipher.encrypt(config.password)
            }
            prefs[KEY_FTP_REMOTE_DIR] = config.remoteDir.trim().ifBlank { "/CrateBackup" }
            prefs[KEY_FTP_AUTO_UPLOAD] = config.autoUploadAfterBackup
        }
    }

    /**
     * 在 DataStore 单次事务内应用动画设置，相邻开关不会覆盖彼此，写入失败交给界面提示。
     *
     * @param change 只修改用户选中的字段，不执行额外 I/O。
     */
    suspend fun updateWorkshop(change: (WorkshopConfig) -> WorkshopConfig) {
        context.crateBackupDataStore.edit { prefs ->
            val next = change(readWorkshop(prefs))
            prefs[KEY_WORKSHOP] = next.mode.name
            prefs[KEY_STATIONS] = next.stations.coerceIn(0, 8)
            prefs[KEY_SIMPLIFY] = next.simplifyWhenHot
            prefs[KEY_PERCENT] = next.showPercent
            prefs[KEY_DISPATCH] = next.quickDispatch
        }
    }

    /**
     * 从偏好快照读取动画配置，不执行额外文件访问。
     *
     * @param prefs 当前事务的偏好快照。
     * @return 旧安装或损坏字段回退到智能模式与自动工位数。
     */
    private fun readWorkshop(prefs: Preferences): WorkshopConfig = WorkshopConfig(
        mode = WorkshopMode.entries.firstOrNull { it.name == prefs[KEY_WORKSHOP] } ?: WorkshopMode.SMART,
        stations = prefs[KEY_STATIONS]?.takeIf { it in 0..8 } ?: 0,
        simplifyWhenHot = prefs[KEY_SIMPLIFY] ?: true,
        showPercent = prefs[KEY_PERCENT] ?: true,
        quickDispatch = prefs[KEY_DISPATCH] ?: true
    )

    /**
     * 在 DataStore 事务内按最新值更新单项，连续调整多条滑杆或切换模式时保留三项独立上限且避免旧快照覆盖新值。
     *
     * @param change 不含 I/O 的偏好变换，写入失败交由调用者提示。
     */
    suspend fun updatePerformance(change: (PerformanceConfig) -> PerformanceConfig) {
        context.crateBackupDataStore.edit { prefs ->
            val next = change(readPerformance(prefs))
            prefs[KEY_PERFORMANCE] = next.mode.name
            prefs[KEY_BACKUP_LIMIT] = next.customBackup.coerceIn(1, 8)
            prefs[KEY_VERIFY_LIMIT] = next.customVerify.coerceIn(1, 8)
            prefs[KEY_RESTORE_LIMIT] = next.customRestore.coerceIn(1, 8)
        }
    }

    /**
     * 从同一偏好快照恢复性能配置，不触发解密或文件访问。
     *
     * @param prefs 当前偏好。
     * @return 缺失或无效的配置按智能模式及默认上限处理。
     */
    private fun readPerformance(prefs: Preferences): PerformanceConfig = PerformanceConfig(
        mode = PerformanceMode.entries.firstOrNull { it.name == prefs[KEY_PERFORMANCE] } ?: PerformanceMode.SMART,
        customBackup = prefs[KEY_BACKUP_LIMIT]?.takeIf { it in 1..8 } ?: 4,
        customVerify = prefs[KEY_VERIFY_LIMIT]?.takeIf { it in 1..8 } ?: 4,
        customRestore = prefs[KEY_RESTORE_LIMIT]?.takeIf { it in 1..8 } ?: 4
    )

    /**
     * 在同一 DataStore 事务中保存运行模式和对应的本地目录，避免任务读到新模式与旧路径的组合。
     * @param mode 用户选择的运行模式。
     * @param directoryPath 当前模式使用的本地目录。
     * @param treeUri 通过当前模式访问检查的目录授权，失败回退时移除。
     * @param previousRootPath 切换出 Root 前的自定义直写目录，供返回 Root 时重新检查。
     */
    suspend fun updateBackupMode(
        mode: BackupMode,
        directoryPath: String,
        treeUri: String?,
        previousRootPath: String?
    ) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_BACKUP_MODE] = mode.name
            prefs[KEY_BACKUP_DIR_PATH] = directoryPath
            if (treeUri == null) prefs.remove(KEY_BACKUP_DIR_TREE_URI) else prefs[KEY_BACKUP_DIR_TREE_URI] = treeUri
            if (previousRootPath != null) prefs[KEY_LAST_ROOT_DIR_PATH] = previousRootPath
        }
    }

    /**
     * 从 DataStore 读取上次退出 Root 时保存的直写目录，读写异常交由调用方提示。
     * @return 尚未探测的历史直写路径，无记录则为空。
     */
    suspend fun lastRootBackupDirectory(): String? = context.crateBackupDataStore.data.first()[KEY_LAST_ROOT_DIR_PATH]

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
     * @param passphrase 默认口令；经 [SecretCipher]（Android Keystore AES-GCM）加密保存，空串时清除保存的口令。
     */
    suspend fun updateEncryption(enabled: Boolean, passphrase: String) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_ENCRYPTION_ENABLED] = enabled
            if (passphrase.isEmpty()) {
                prefs.remove(KEY_DEFAULT_PASSPHRASE_B64)
            } else {
                prefs[KEY_DEFAULT_PASSPHRASE_B64] = SecretCipher.encrypt(passphrase)
            }
        }
    }

    /**
     * 更新块级去重仓（FastCDC）开关。
     *
     * @param enabled 是否启用省空间块级去重仓。
     */
    suspend fun updateCdcDedupeEnabled(enabled: Boolean) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_CDC_DEDUPE_ENABLED] = enabled
        }
    }

    /**
     * 持久化定时自动增量备份策略配置。
     *
     * 对保留份数、执行小时与执行分钟做范围钳制，确保落盘数据始终合法。
     *
     * @param config 新的定时备份策略配置。
     */
    suspend fun updateScheduleConfig(config: ScheduleBackupConfig) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_SCHEDULE_ENABLED] = config.enabled
            prefs[KEY_SCHEDULE_CHARGING] = config.requireCharging
            prefs[KEY_SCHEDULE_WIFI] = config.requireWifi
            prefs[KEY_SCHEDULE_NIGHT_ONLY] = config.nightOnly
            prefs[KEY_SCHEDULE_MAX_RETAINED] = config.maxRetainedSnapshots.coerceIn(1, 50)
            prefs[KEY_SCHEDULE_HOUR] = config.scheduledHour.coerceIn(0, 23)
            prefs[KEY_SCHEDULE_MINUTE] = config.scheduledMinute.coerceIn(0, 59)
        }
    }

    /**
     * 持久化后台保活前台服务开关配置。
     *
     * @param config 后台保活配置。
     */
    suspend fun updateKeepAliveConfig(config: KeepAliveConfig) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_KEEP_ALIVE_ENABLED] = config.enabled
        }
    }

    /**
     * 持久化云端 / NAS（WebDAV / SFTP / SMB）远程存储配置；密码经 [SecretCipher]（Android Keystore AES-GCM）加密保存且绝不写日志。
     *
     * @param config 新的远程存储配置。
     */
    suspend fun updateCloudConfig(config: CloudRemoteConfig) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_CLOUD_PROTOCOL] = config.protocol.name
            prefs[KEY_CLOUD_HOST] = config.host.trim()
            prefs[KEY_CLOUD_PORT] = config.port.coerceIn(1, 65535)
            prefs[KEY_CLOUD_USERNAME] = config.username.trim()
            if (config.password.isEmpty()) {
                prefs.remove(KEY_CLOUD_PASSWORD_B64)
            } else {
                prefs[KEY_CLOUD_PASSWORD_B64] = SecretCipher.encrypt(config.password)
            }
            prefs[KEY_CLOUD_REMOTE_PATH] = config.remotePath.trim().ifBlank { "/CrateBackup" }
            prefs[KEY_CLOUD_USE_TLS] = config.useTls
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
     * 更新打包与解包动画是否显示经隐私模糊处理后的真实照片/视频缩略图。
     *
     * 缩略图全程在内存采样且不写入磁盘；关闭后动画舞台与队列卡片将回退为对应扩展类型的专属图标与配色网格。
     *
     * @param enabled `true` 表示开启模糊缩略图展示，`false` 表示仅展示专属图标与配色网格。
     */
    suspend fun updateShowMediaThumbnailsInAnimation(enabled: Boolean) {
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_SHOW_MEDIA_THUMBNAILS_IN_ANIMATION] = enabled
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
     * 将备份输出目录恢复为应用默认本地目录，并清除已保存的 SAF 目录树 URI 配置。
     *
     * 本方法仅修改 DataStore 偏好设置，不删除任何本地或外部目录中的已有归档文件；
     * 持久化 URI 权限的释放由上层 ViewModel 通过 `ContentResolver` 负责。
     *
     * @return 恢复后的默认备份目录绝对路径。
     */
    suspend fun resetBackupDirectoryToDefault(): String {
        val defaultPath = defaultBackupDirPath()
        context.crateBackupDataStore.edit { prefs ->
            prefs[KEY_BACKUP_DIR_PATH] = defaultPath
            prefs.remove(KEY_BACKUP_DIR_TREE_URI)
            prefs.remove(KEY_LAST_ROOT_DIR_PATH)
        }
        return defaultPath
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
            ?.let { stored -> SecretCipher.decrypt(stored) }
            .orEmpty()

        val themeStyle = runCatching {
            AppThemeStyle.valueOf(
                prefs[KEY_THEME_STYLE] ?: AppThemeStyle.CARTOON_CRAFT.name
            )
        }.getOrDefault(AppThemeStyle.CARTOON_CRAFT)

        val decodedFtpPassword = prefs[KEY_FTP_PASSWORD_B64]
            ?.let { stored -> SecretCipher.decrypt(stored) }
            .orEmpty()

        val ftpConfig = FtpConfig(
            host = prefs[KEY_FTP_HOST].orEmpty(),
            port = (prefs[KEY_FTP_PORT] ?: 21).coerceIn(1, 65535),
            username = prefs[KEY_FTP_USERNAME].orEmpty(),
            password = decodedFtpPassword,
            remoteDir = prefs[KEY_FTP_REMOTE_DIR]?.takeIf { it.isNotBlank() } ?: "/CrateBackup",
            autoUploadAfterBackup = prefs[KEY_FTP_AUTO_UPLOAD] ?: false
        )

        val cloudProtocol = runCatching {
            CloudProtocol.valueOf(prefs[KEY_CLOUD_PROTOCOL] ?: CloudProtocol.WEBDAV.name)
        }.getOrDefault(CloudProtocol.WEBDAV)

        val decodedCloudPassword = prefs[KEY_CLOUD_PASSWORD_B64]
            ?.let { stored -> SecretCipher.decrypt(stored) }
            .orEmpty()

        val cloudConfig = CloudRemoteConfig(
            protocol = cloudProtocol,
            host = prefs[KEY_CLOUD_HOST].orEmpty(),
            port = (prefs[KEY_CLOUD_PORT] ?: cloudProtocol.defaultPort).coerceIn(1, 65535),
            username = prefs[KEY_CLOUD_USERNAME].orEmpty(),
            password = decodedCloudPassword,
            remotePath = prefs[KEY_CLOUD_REMOTE_PATH]?.takeIf { it.isNotBlank() } ?: "/CrateBackup",
            useTls = prefs[KEY_CLOUD_USE_TLS] ?: true
        )

        val scheduleConfig = ScheduleBackupConfig(
            enabled = prefs[KEY_SCHEDULE_ENABLED] ?: false,
            requireCharging = prefs[KEY_SCHEDULE_CHARGING] ?: true,
            requireWifi = prefs[KEY_SCHEDULE_WIFI] ?: true,
            nightOnly = prefs[KEY_SCHEDULE_NIGHT_ONLY] ?: true,
            maxRetainedSnapshots = (prefs[KEY_SCHEDULE_MAX_RETAINED] ?: 5).coerceIn(1, 50),
            scheduledHour = (prefs[KEY_SCHEDULE_HOUR] ?: ScheduleBackupConfig.DEFAULT_SCHEDULED_HOUR)
                .coerceIn(0, 23),
            scheduledMinute = (prefs[KEY_SCHEDULE_MINUTE] ?: ScheduleBackupConfig.DEFAULT_SCHEDULED_MINUTE)
                .coerceIn(0, 59)
        )

        val keepAliveConfig = KeepAliveConfig(
            enabled = prefs[KEY_KEEP_ALIVE_ENABLED] ?: false
        )

        return BackupSettings(
            oobeCompleted = prefs[KEY_OOBE_COMPLETED] ?: false,
            mode = mode,
            backupDirPath = backupDirPath,
            backupDirTreeUri = prefs[KEY_BACKUP_DIR_TREE_URI],
            compressionLevel = compressionLevel,
            performance = readPerformance(prefs),
            workshop = readWorkshop(prefs),
            encryptionEnabled = prefs[KEY_ENCRYPTION_ENABLED] ?: false,
            defaultPassphrase = decodedPassphrase,
            includeSystemApps = prefs[KEY_INCLUDE_SYSTEM_APPS] ?: false,
            themeStyle = themeStyle,
            incrementalEnabled = prefs[KEY_INCREMENTAL_ENABLED] ?: false,
            ftpConfig = ftpConfig,
            cdcDedupeEnabled = prefs[KEY_CDC_DEDUPE_ENABLED] ?: false,
            scheduleConfig = scheduleConfig,
            keepAliveConfig = keepAliveConfig,
            cloudConfig = cloudConfig,
            showMediaThumbnailsInAnimation = prefs[KEY_SHOW_MEDIA_THUMBNAILS_IN_ANIMATION] ?: true
        )
    }

    companion object {
        private val KEY_OOBE_COMPLETED = booleanPreferencesKey("oobe_completed")
        private val KEY_BACKUP_MODE = stringPreferencesKey("backup_mode")
        private val KEY_BACKUP_DIR_PATH = stringPreferencesKey("backup_dir_path")
        /** 切回 Root 时可恢复的旧直写目录，显式重置目录时同时清除。 */
        private val KEY_LAST_ROOT_DIR_PATH = stringPreferencesKey("last_root_backup_dir_path")
        private val KEY_BACKUP_DIR_TREE_URI = stringPreferencesKey("backup_dir_tree_uri")
        private val KEY_COMPRESSION_LEVEL = stringPreferencesKey("compression_level")
        /** 持久化性能预设及三项互相独立的自定义上限。 */
        private val KEY_PERFORMANCE = stringPreferencesKey("performance_mode")
        /** 自定义应用备份上限。 */
        private val KEY_BACKUP_LIMIT = intPreferencesKey("performance_backup_limit")
        /** 自定义完整性校验上限。 */
        private val KEY_VERIFY_LIMIT = intPreferencesKey("performance_verify_limit")
        /** 自定义应用恢复上限。 */
        private val KEY_RESTORE_LIMIT = intPreferencesKey("performance_restore_limit")
        /** 舞台渲染模式。 */
        private val KEY_WORKSHOP = stringPreferencesKey("workshop_mode")
        /** 工位上限独立于真实并发数。 */
        private val KEY_STATIONS = intPreferencesKey("workshop_stations")
        /** 系统温控下是否主动简化。 */
        private val KEY_SIMPLIFY = booleanPreferencesKey("workshop_simplify")
        /** 单项上是否显示进度数字。 */
        private val KEY_PERCENT = booleanPreferencesKey("workshop_percent")
        /** 工位紧张时是否缩短退场。 */
        private val KEY_DISPATCH = booleanPreferencesKey("workshop_dispatch")
        private val KEY_ENCRYPTION_ENABLED = booleanPreferencesKey("encryption_enabled")
        private val KEY_DEFAULT_PASSPHRASE_B64 = stringPreferencesKey("default_passphrase_b64")
        private val KEY_INCLUDE_SYSTEM_APPS = booleanPreferencesKey("include_system_apps")
        private val KEY_THEME_STYLE = stringPreferencesKey("theme_style")
        private val KEY_INCREMENTAL_ENABLED = booleanPreferencesKey("incremental_enabled")
        private val KEY_FTP_HOST = stringPreferencesKey("ftp_host")
        private val KEY_FTP_PORT = intPreferencesKey("ftp_port")
        private val KEY_FTP_USERNAME = stringPreferencesKey("ftp_username")
        private val KEY_FTP_PASSWORD_B64 = stringPreferencesKey("ftp_password_b64")
        private val KEY_FTP_REMOTE_DIR = stringPreferencesKey("ftp_remote_dir")
        private val KEY_FTP_AUTO_UPLOAD = booleanPreferencesKey("ftp_auto_upload")
        private val KEY_CDC_DEDUPE_ENABLED = booleanPreferencesKey("cdc_dedupe_enabled")
        private val KEY_SCHEDULE_ENABLED = booleanPreferencesKey("schedule_enabled")
        private val KEY_SCHEDULE_CHARGING = booleanPreferencesKey("schedule_charging")
        private val KEY_SCHEDULE_WIFI = booleanPreferencesKey("schedule_wifi")
        private val KEY_SCHEDULE_NIGHT_ONLY = booleanPreferencesKey("schedule_night_only")
        private val KEY_SCHEDULE_MAX_RETAINED = intPreferencesKey("schedule_max_retained")
        private val KEY_SCHEDULE_HOUR = intPreferencesKey("schedule_hour")
        private val KEY_SCHEDULE_MINUTE = intPreferencesKey("schedule_minute")
        private val KEY_KEEP_ALIVE_ENABLED = booleanPreferencesKey("keep_alive_enabled")
        private val KEY_CLOUD_PROTOCOL = stringPreferencesKey("cloud_protocol")
        private val KEY_CLOUD_HOST = stringPreferencesKey("cloud_host")
        private val KEY_CLOUD_PORT = intPreferencesKey("cloud_port")
        private val KEY_CLOUD_USERNAME = stringPreferencesKey("cloud_username")
        private val KEY_CLOUD_PASSWORD_B64 = stringPreferencesKey("cloud_password_b64")
        private val KEY_CLOUD_REMOTE_PATH = stringPreferencesKey("cloud_remote_path")
        private val KEY_CLOUD_USE_TLS = booleanPreferencesKey("cloud_use_tls")
        private val KEY_SHOW_MEDIA_THUMBNAILS_IN_ANIMATION =
            booleanPreferencesKey("show_media_thumbnails_in_animation")
    }
}
