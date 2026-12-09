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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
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
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.viewmodel.CrateBackupUiState

/**
 * 工坊设置界面（完整适配卡通纸箱工坊与 Material Design 3 浅/深色主题）。
 *
 * 提供以下完整配置项：
 * - 界面主题风格实时切换（`卡通纸箱工坊` / `Material Design 3`）。
 * - 随时切换 Root 全量模式 / 无 Root 轻享模式 + 实时重新检测 Root 按钮。
 * - zstd 压缩等级切换（极速 / 均衡 / 高压缩）。
 * - ChaCha20-Poly1305 归档加密开关与默认口令掩码输入。
 * - SAF 备份目录查看与重新选择。
 * - 显示系统应用开关。
 * - 底部展示 CrateBackup 版本与 Rust 原生引擎版本号。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onUpdateThemeStyle 切换界面主题风格回调。
 * @param onCheckRoot 重新检测 Root 权限回调。
 * @param onUpdateBackupMode 切换备份模式回调。
 * @param onUpdateCompressionLevel 切换压缩等级回调。
 * @param onUpdateEncryption 更新加密开关与默认口令回调。
 * @param onUpdateIncrementalEnabled 切换 Rust BLAKE3 增量备份开关回调。
 * @param onUpdateIncludeSystemApps 切换是否显示系统应用回调。
 * @param onUpdateBackupDirectory 更新备份目录与 SAF Tree URI 回调。
 * @param onOpenTransferHub 打开局域网互传 / FTP / 性能压测实验室回调。
 */
@Composable
fun SettingsScreen(
    uiState: CrateBackupUiState,
    onUpdateThemeStyle: (AppThemeStyle) -> Unit,
    onCheckRoot: () -> Unit,
    onUpdateBackupMode: (BackupMode) -> Unit,
    onUpdateCompressionLevel: (CompressionLevel) -> Unit,
    onUpdateEncryption: (enabled: Boolean, passphrase: String) -> Unit,
    onUpdateIncrementalEnabled: (Boolean) -> Unit,
    onUpdateIncludeSystemApps: (Boolean) -> Unit,
    onUpdateBackupDirectory: (dirPath: String, treeUri: String?) -> Unit,
    onOpenTransferHub: () -> Unit
) {
    val context = LocalContext.current
    val settings = uiState.settings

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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "工坊设置",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground
        )

        // 0. 界面主题风格设置（实时热切换 卡通纸箱工坊 / Material Design 3）。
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

        // 1. 备份模式设置（随时切换 Root / 无Root + 重新检测）。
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
                        text = if (uiState.rootAvailable) "Root 可用" else "未检测到 Root",
                        icon = Icons.Rounded.Refresh,
                        containerColor = if (uiState.rootAvailable) {
                            CrateColors.StampGreenLight
                        } else {
                            CrateColors.KraftPaperSurface
                        },
                        contentColor = if (uiState.rootAvailable) {
                            CrateColors.StampGreen
                        } else {
                            CrateColors.InkSecondary
                        },
                        onClick = onCheckRoot
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CartoonButton(
                        text = "Root 全量",
                        containerColor = if (settings.mode == BackupMode.ROOT) {
                            CrateColors.TapeAmber
                        } else {
                            CrateColors.KraftPaperSurface
                        },
                        modifier = Modifier.weight(1f),
                        onClick = { onUpdateBackupMode(BackupMode.ROOT) }
                    )
                    CartoonButton(
                        text = "无 Root 轻享",
                        containerColor = if (settings.mode == BackupMode.NON_ROOT) {
                            CrateColors.TapeAmber
                        } else {
                            CrateColors.KraftPaperSurface
                        },
                        modifier = Modifier.weight(1f),
                        onClick = { onUpdateBackupMode(BackupMode.NON_ROOT) }
                    )
                }

                Text(
                    text = if (settings.mode == BackupMode.ROOT) {
                        "当前为完整模式：备份应用本体、应用数据与登录状态及分身空间。"
                    } else {
                        "当前为轻享模式：备份应用安装包与可读外部文件。"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 2. 压缩模式选择（极速 / 均衡 / 省空间）。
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

        // 3. 密码保护设置。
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

        // 4. 备份存放目录与 SAF 目录选择器。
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

        // 4.5. 智能增量备份开关与局域网/FTP 传输入口。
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

        // 5. 应用扫描过滤开关。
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

        // 6. 底部简洁版本信息页脚。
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

        Spacer(modifier = Modifier.height(8.dp))
    }
}
