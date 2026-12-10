package io.cratebackup.app.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.domain.ScheduleBackupConfig
import io.cratebackup.app.service.BatteryOptimizationHelper
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.theme.CrateColors

/**
 * 工坊设置界面（完整适配卡通纸箱工坊与 Material Design 3 浅/深色主题）。
 *
 * 性能与结构约定：
 * - 采用 [LazyColumn] 按需组合各配置卡片，避免一次性测量整页所有表单与动画节点。
 * - 仅接收设置页直接依赖的细粒度状态字段，隔离后台应用扫描与归档进度变化引发的无效重组。
 *
 * @param settings 当前持久化的全局备份设置。
 * @param rootAvailable 当前设备是否检测到可用 Root 权限。
 * @param shizukuAvailable 当前设备是否检测到运行中的 Shizuku 服务。
 * @param shizukuGranted 当前应用是否已获得 Shizuku 授权。
 * @param batteryOptimizationIgnored 当前应用是否已加入系统电池优化白名单。
 * @param onUpdateThemeStyle 切换界面主题风格回调。
 * @param onCheckRoot 重新检测 Root 权限回调。
 * @param onCheckShizuku 重新检测 Shizuku 服务状态回调。
 * @param onRequestShizukuPermission 请求 Shizuku 授权回调。
 * @param onUpdateBackupMode 切换备份模式回调。
 * @param onUpdateCompressionLevel 切换压缩等级回调。
 * @param onUpdateEncryption 更新加密开关与默认口令回调。
 * @param onUpdateIncrementalEnabled 切换 Rust BLAKE3 增量备份开关回调。
 * @param onUpdateCdcDedupeEnabled 切换省空间块级去重仓开关回调。
 * @param onPruneCdcVault 触发冗余数据块清理回调。
 * @param onUpdateScheduleConfig 更新定时自动增量备份策略回调。
 * @param onUpdateKeepAliveEnabled 切换后台保活守护通知回调。
 * @param onUpdateIncludeSystemApps 切换是否显示系统应用回调。
 * @param onUpdateBackupDirectory 更新备份目录与 SAF Tree URI 回调。
 * @param onOpenTransferHub 打开局域网互传 / FTP / 性能压测实验室回调。
 */
@Composable
fun SettingsScreen(
    settings: BackupSettings,
    rootAvailable: Boolean,
    shizukuAvailable: Boolean,
    shizukuGranted: Boolean,
    batteryOptimizationIgnored: Boolean,
    onUpdateThemeStyle: (AppThemeStyle) -> Unit,
    onCheckRoot: () -> Unit,
    onCheckShizuku: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onUpdateBackupMode: (BackupMode) -> Unit,
    onUpdateCompressionLevel: (CompressionLevel) -> Unit,
    onUpdateEncryption: (enabled: Boolean, passphrase: String) -> Unit,
    onUpdateIncrementalEnabled: (Boolean) -> Unit,
    onUpdateCdcDedupeEnabled: (Boolean) -> Unit,
    onPruneCdcVault: () -> Unit,
    onUpdateScheduleConfig: (ScheduleBackupConfig) -> Unit,
    onUpdateKeepAliveEnabled: (Boolean) -> Unit,
    onUpdateIncludeSystemApps: (Boolean) -> Unit,
    onUpdateBackupDirectory: (dirPath: String, treeUri: String?) -> Unit,
    onOpenTransferHub: () -> Unit
) {
    val context = LocalContext.current

    var passphraseDraft by remember(settings.defaultPassphrase) {
        mutableStateOf(settings.defaultPassphrase)
    }
    var passphraseVisible by remember { mutableStateOf(false) }

    val dirPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            onUpdateBackupDirectory(settings.backupDirPath, uri.toString())
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "settings_header") {
            Text(
                text = "工坊设置",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        // 0. 界面主题风格设置（实时热切换 卡通纸箱工坊 / Material Design 3）。
        item(key = "settings_theme_style") {
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Palette,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "界面主题风格",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    AppThemeStyle.entries.forEach { style ->
                        val selected = settings.themeStyle == style
                        CartoonButton(
                            text = style.label,
                            containerColor = if (selected) {
                                CrateColors.TapeAmber
                            } else {
                                CrateColors.KraftPaperSurface
                            },
                            modifier = Modifier.weight(1f),
                            onClick = { onUpdateThemeStyle(style) }
                        )
                    }
                }

                Text(
                    text = if (settings.themeStyle == AppThemeStyle.MATERIAL_YOU) {
                        "当前为 Material Design 3：Android 12+ 自动启用莫奈动态取色并跟随系统深浅色。"
                    } else {
                        "当前为卡通纸箱工坊：温暖牛皮纸底色与手绘墨线卡片风格。"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        }

        // 1. 备份模式设置（Root / Shizuku / 无 Root 三模式 + 授权检测）。
        item(key = "settings_backup_mode") {
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "备份模式",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                    )
                    CartoonChip(
                        text = when {
                            rootAvailable -> "Root 可用"
                            shizukuGranted -> "Shizuku 已授权"
                            shizukuAvailable -> "Shizuku 待授权"
                            else -> "刷新权限"
                        },
                        icon = Icons.Rounded.Refresh,
                        containerColor = if (rootAvailable || shizukuGranted) {
                            CrateColors.StampGreenLight
                        } else {
                            CrateColors.KraftPaperSurface
                        },
                        onClick = {
                            onCheckRoot()
                            onCheckShizuku()
                        }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CartoonButton(
                        text = "Root",
                        containerColor = if (settings.mode == BackupMode.ROOT) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                        modifier = Modifier.weight(1f),
                        onClick = { onUpdateBackupMode(BackupMode.ROOT) }
                    )
                    CartoonButton(
                        text = "Shizuku",
                        containerColor = if (settings.mode == BackupMode.SHIZUKU) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                        modifier = Modifier.weight(1f),
                        onClick = { onUpdateBackupMode(BackupMode.SHIZUKU) }
                    )
                    CartoonButton(
                        text = "无 Root",
                        containerColor = if (settings.mode == BackupMode.NON_ROOT) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                        modifier = Modifier.weight(1f),
                        onClick = { onUpdateBackupMode(BackupMode.NON_ROOT) }
                    )
                }

                if (settings.mode == BackupMode.SHIZUKU && shizukuAvailable && !shizukuGranted) {
                    CartoonButton(
                        text = "请求 Shizuku 授权",
                        leadingIcon = Icons.Rounded.Bolt,
                        containerColor = CrateColors.StampGreenLight,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onRequestShizukuPermission
                    )
                }

                Text(
                    text = when (settings.mode) {
                        BackupMode.ROOT -> "当前为 Root 完整模式：备份应用本体、应用数据与登录状态及分身空间。"
                        BackupMode.SHIZUKU -> "当前为 Shizuku 增强模式：免 Root 静默装包并支持外部应用数据目录。"
                        BackupMode.NON_ROOT -> "当前为轻享模式：备份应用安装包与可读外部文件。"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        }

        // 2. 压缩模式选择（极速 / 均衡 / 省空间）。
        item(key = "settings_compression") {
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "压缩模式",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CompressionLevel.entries.forEach { level ->
                        val selected = settings.compressionLevel == level
                        val friendlyLabel = when (level) {
                            CompressionLevel.FAST -> "极速"
                            CompressionLevel.BALANCED -> "均衡"
                            CompressionLevel.ULTRA -> "省空间"
                        }
                        CartoonButton(
                            text = friendlyLabel,
                            containerColor = if (selected) {
                                CrateColors.TapeAmber
                            } else {
                                CrateColors.KraftPaperSurface
                            },
                            modifier = Modifier.weight(1f),
                            onClick = { onUpdateCompressionLevel(level) }
                        )
                    }
                }
            }
        }
        }

        // 3. 密码保护设置。
        item(key = "settings_encryption") {
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                        Column {
                            Text(
                                text = "密码保护",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                            )
                            Text(
                                text = "为备份文件设置加密密码，防止隐私泄露",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Switch(
                        checked = settings.encryptionEnabled,
                        onCheckedChange = { enabled ->
                            onUpdateEncryption(enabled, passphraseDraft)
                        }
                    )
                }

                if (settings.encryptionEnabled) {
                    OutlinedTextField(
                        value = passphraseDraft,
                        onValueChange = { passphraseDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("默认加密口令（留空则每次打包时弹窗询问）") },
                        visualTransformation = if (passphraseVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        trailingIcon = {
                            IconButton(onClick = { passphraseVisible = !passphraseVisible }) {
                                Icon(
                                    imageVector = if (passphraseVisible) {
                                        Icons.Rounded.VisibilityOff
                                    } else {
                                        Icons.Rounded.Visibility
                                    },
                                    contentDescription = if (passphraseVisible) "隐藏口令" else "显示口令"
                                )
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                        )
                    )
                    CartoonButton(
                        text = "保存默认口令",
                        leadingIcon = Icons.Rounded.Save,
                        containerColor = CrateColors.KraftPaperSurface,
                        onClick = { onUpdateEncryption(true, passphraseDraft) }
                    )
                }
            }
        }
        }

        // 4. 备份存放目录与 SAF 目录选择器。
        item(key = "settings_backup_dir") {
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "备份存放目录",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                )
                Text(
                    text = settings.backupDirTreeUri ?: settings.backupDirPath.ifBlank {
                        "默认应用外部专属归档目录"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                CartoonButton(
                    text = "选择自定义目录",
                    leadingIcon = Icons.Rounded.FolderOpen,
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = { dirPicker.launch(null) }
                )
            }
        }
        }

        // 4.5. 智能增量备份开关与局域网/FTP 传输入口。
        item(key = "settings_incremental") {
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "智能增量备份",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                    )
                    Text(
                        text = "仅打包新增或变动文件并跳过未改动数据，还原时自动合并",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.incrementalEnabled,
                    onCheckedChange = onUpdateIncrementalEnabled
                )
            }
        }
        }

        item(key = "settings_transfer_hub") {
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            onClick = onOpenTransferHub,
            contentPadding = PaddingValues(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SwapHoriz,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Column {
                        Text(
                            text = "局域网与 FTP 传输",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                        )
                        Text(
                            text = "局域网自动发现互传 · FTP 远程备份",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                CartoonChip(text = "进入", containerColor = CrateColors.TapeAmber)
            }
        }
        }

        // 4.6. 省空间块级去重仓设置。
        item(key = "settings_cdc_dedupe") {
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "省空间块级去重仓",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                        )
                        Text(
                            text = "多版本与多应用共享相同数据块，大幅节省存储占用",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.cdcDedupeEnabled,
                        onCheckedChange = onUpdateCdcDedupeEnabled
                    )
                }
                CartoonButton(
                    text = "清理冗余数据块",
                    leadingIcon = Icons.Rounded.CleaningServices,
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = onPruneCdcVault
                )
            }
        }
        }

        // 4.7. 定时自动增量备份策略卡片。
        item(key = "settings_schedule") {
        val sched = settings.scheduleConfig
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Schedule, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Column {
                            Text(
                                text = "定时自动增量备份",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                            )
                            Text(
                                text = "自动定时增量备份并清理过期未锁定快照",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Switch(
                        checked = sched.enabled,
                        onCheckedChange = { onUpdateScheduleConfig(sched.copy(enabled = it)) }
                    )
                }

                if (sched.enabled) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CartoonChip(
                            text = "仅充电",
                            containerColor = if (sched.requireCharging) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                            onClick = { onUpdateScheduleConfig(sched.copy(requireCharging = !sched.requireCharging)) }
                        )
                        CartoonChip(
                            text = "仅 Wi-Fi",
                            containerColor = if (sched.requireWifi) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                            onClick = { onUpdateScheduleConfig(sched.copy(requireWifi = !sched.requireWifi)) }
                        )
                        CartoonChip(
                            text = "仅夜间",
                            containerColor = if (sched.nightOnly) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                            onClick = { onUpdateScheduleConfig(sched.copy(nightOnly = !sched.nightOnly)) }
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "保留最近份数：",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        listOf(3, 5, 10).forEach { keep ->
                            CartoonChip(
                                text = "${keep}份",
                                containerColor = if (sched.maxRetainedSnapshots == keep) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                                onClick = { onUpdateScheduleConfig(sched.copy(maxRetainedSnapshots = keep)) }
                            )
                        }
                    }
                }
            }
        }
        }

        // 4.8. 后台保活与电池优化设置卡片。
        item(key = "settings_keep_alive") {
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Shield, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Column {
                            Text(
                                text = "后台保活守护通知",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                            )
                            Text(
                                text = "防止大文件打包与夜间定时任务被系统终止",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Switch(
                        checked = settings.keepAliveConfig.enabled,
                        onCheckedChange = onUpdateKeepAliveEnabled
                    )
                }
                CartoonButton(
                    text = if (batteryOptimizationIgnored) "已加入电池优化白名单" else "申请忽略电池优化白名单",
                    leadingIcon = Icons.Rounded.BatteryChargingFull,
                    enabled = !batteryOptimizationIgnored,
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = {
                        runCatching {
                            context.startActivity(
                                BatteryOptimizationHelper.buildIgnoreBatteryOptimizationIntent(context)
                            )
                        }
                    }
                )
            }
        }
        }

        // 5. 应用扫描过滤开关。
        item(key = "settings_system_apps") {
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "显示系统应用",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                    )
                    Text(
                        text = "开启后应用选择列表将包含系统预装应用",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.includeSystemApps,
                    onCheckedChange = onUpdateIncludeSystemApps
                )
            }
        }
        }

        // 6. 底部简洁版本信息页脚。
        item(key = "settings_footer") {
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.KraftPaperSurface,
            contentPadding = PaddingValues(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "CrateBackup v1.0",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = "高级备份 · 安全、极速、温暖的本地备份工坊",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        }

        item(key = "settings_bottom_spacer") {
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}
