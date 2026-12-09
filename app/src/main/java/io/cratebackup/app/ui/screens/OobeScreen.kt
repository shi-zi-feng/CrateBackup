package io.cratebackup.app.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.service.BatteryOptimizationHelper
import io.cratebackup.app.ui.animation.CartoonBoxMascot
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.viewmodel.CrateBackupUiState

/**
 * 首次启动四步式 OOBE 引导页。
 *
 * - **第 1 步（1/3 视觉主题）**：卡通纸箱工坊 / Material Design 3，点选实时热切换预览。
 * - **第 2 步（运行模式）**：Root 全量模式 / Shizuku 增强模式 / 无 Root 轻享模式。
 * - **第 3 步（备份目录）**：选择并授权备份目录，或沿用默认目录。
 * - **第 4 步（后台守护 · 可选）**：电池优化白名单、后台保活通知与夜间自动增量备份。
 *
 * @param uiState 当前全局 UI 状态。
 * @param onUpdateThemeStyle 实时切换界面主题风格回调。
 * @param onCheckRoot 重新检测设备 Root 权限回调。
 * @param onCheckShizuku 重新检测 Shizuku 服务状态回调。
 * @param onRequestShizukuPermission 请求 Shizuku 授权回调。
 * @param onCompleteOobe 完成引导进入主界面回调。
 */
@Composable
fun OobeScreen(
    uiState: CrateBackupUiState,
    onUpdateThemeStyle: (AppThemeStyle) -> Unit,
    onCheckRoot: () -> Unit,
    onCheckShizuku: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onCompleteOobe: (
        mode: BackupMode,
        customDirPath: String?,
        treeUri: String?,
        themeStyle: AppThemeStyle,
        keepAliveEnabled: Boolean,
        enableAutoSchedule: Boolean
    ) -> Unit
) {
    val context = LocalContext.current
    var currentStep by rememberSaveable { mutableIntStateOf(1) }
    var selectedMode by remember(uiState.rootAvailable, uiState.shizukuAvailable) {
        mutableStateOf(
            when {
                uiState.rootAvailable -> BackupMode.ROOT
                uiState.shizukuAvailable -> BackupMode.SHIZUKU
                else -> BackupMode.NON_ROOT
            }
        )
    }
    var selectedTreeUri by rememberSaveable { mutableStateOf(uiState.settings.backupDirTreeUri) }
    var directoryError by rememberSaveable { mutableStateOf<String?>(null) }
    var keepAliveChecked by rememberSaveable { mutableStateOf(false) }
    var autoScheduleChecked by rememberSaveable { mutableStateOf(false) }
    val selectedTheme = uiState.settings.themeStyle

    val directoryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                check(DocumentFile.fromTreeUri(context, uri)?.canWrite() == true) {
                    "所选目录不可写，请重新选择并授予读写权限"
                }
            }.onSuccess {
                selectedTreeUri = uri.toString()
                directoryError = null
            }.onFailure {
                directoryError = "无法访问所选目录，请重新选择并授予读写权限"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 顶部步骤指示胶囊。
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "CrateBackup · 首次设置",
                style = MaterialTheme.typography.titleMedium.copy(
                    color = MaterialTheme.colorScheme.onBackground,
                    fontWeight = FontWeight.ExtraBold
                )
            )
            CartoonChip(
                text = when (currentStep) {
                    1 -> "1 / 4 · 视觉主题"
                    2 -> "2 / 4 · 运行模式"
                    3 -> "3 / 4 · 备份目录"
                    else -> "4 / 4 · 后台守护"
                },
                containerColor = CrateColors.TapeAmber
            )
        }

        when (currentStep) {
            1 -> {
                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = CrateColors.KraftPaperSurface,
                    contentPadding = PaddingValues(16.dp)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        CartoonBoxMascot(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(162.dp)
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "欢迎来到 CrateBackup",
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "挑选你最喜欢的界面风格（点选立即实时预览）",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                OobeOptionCard(
                    title = "卡通纸箱工坊",
                    badgeText = "特色默认",
                    badgePositive = true,
                    description = "温暖牛皮纸底色、手绘粗墨线描边与硬质投影，充满手工打包乐趣。",
                    selected = selectedTheme == AppThemeStyle.CARTOON_CRAFT,
                    icon = Icons.Rounded.Inventory2,
                    onClick = { onUpdateThemeStyle(AppThemeStyle.CARTOON_CRAFT) }
                )

                OobeOptionCard(
                    title = "Material Design 3（莫奈动态取色）",
                    badgeText = "系统原生",
                    badgePositive = true,
                    description = "纯净 MD3 圆润卡片与吨位层次，自动跟随壁纸莫奈取色与系统深浅色模式。",
                    selected = selectedTheme == AppThemeStyle.MATERIAL_YOU,
                    icon = Icons.Rounded.AutoAwesome,
                    onClick = { onUpdateThemeStyle(AppThemeStyle.MATERIAL_YOU) }
                )

                CartoonButton(
                    text = "下一步",
                    leadingIcon = Icons.AutoMirrored.Rounded.ArrowForward,
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { currentStep = 2 }
                )
            }

            2 -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "选择运行模式",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    CartoonChip(
                        text = "刷新权限",
                        icon = Icons.Rounded.Refresh,
                        containerColor = CrateColors.KraftPaperSurface,
                        onClick = {
                            onCheckRoot()
                            onCheckShizuku()
                        }
                    )
                }

                OobeOptionCard(
                    title = "Root 全量模式",
                    badgeText = if (uiState.rootAvailable) "设备可用" else "需 Root",
                    badgePositive = uiState.rootAvailable,
                    description = "完整备份应用本体、应用数据与登录状态、分身空间与扩展资源，还原后保留本地存档。",
                    selected = selectedMode == BackupMode.ROOT,
                    icon = Icons.Rounded.AdminPanelSettings,
                    onClick = { selectedMode = BackupMode.ROOT }
                )

                OobeOptionCard(
                    title = "Shizuku 增强模式",
                    badgeText = when {
                        uiState.shizukuGranted -> "已授权"
                        uiState.shizukuAvailable -> "可授权"
                        else -> "未运行"
                    },
                    badgePositive = uiState.shizukuGranted || uiState.shizukuAvailable,
                    description = "免 Root 静默安装应用及分包，并支持备份外部应用数据目录。",
                    selected = selectedMode == BackupMode.SHIZUKU,
                    icon = Icons.Rounded.Bolt,
                    onClick = { selectedMode = BackupMode.SHIZUKU }
                )

                if (selectedMode == BackupMode.SHIZUKU && uiState.shizukuAvailable && !uiState.shizukuGranted) {
                    CartoonButton(
                        text = "一键请求 Shizuku 授权",
                        leadingIcon = Icons.Rounded.Bolt,
                        containerColor = CrateColors.StampGreenLight,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onRequestShizukuPermission
                    )
                }

                OobeOptionCard(
                    title = "无 Root 轻享模式",
                    badgeText = "零门槛推荐",
                    badgePositive = true,
                    description = "无需额外权限，备份应用安装包与可读外部文件，还原时拉起系统安全安装器。",
                    selected = selectedMode == BackupMode.NON_ROOT,
                    icon = Icons.Rounded.VerifiedUser,
                    onClick = { selectedMode = BackupMode.NON_ROOT }
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CartoonButton(
                        text = "上一步",
                        leadingIcon = Icons.AutoMirrored.Rounded.ArrowBack,
                        containerColor = CrateColors.KraftPaperSurface,
                        modifier = Modifier.weight(0.42f),
                        onClick = { currentStep = 1 }
                    )
                    CartoonButton(
                        text = "下一步 · 备份目录",
                        leadingIcon = Icons.AutoMirrored.Rounded.ArrowForward,
                        containerColor = CrateColors.TapeAmber,
                        modifier = Modifier.weight(0.58f),
                        onClick = { currentStep = 3 }
                    )
                }
            }

            3 -> {
                Text(
                    text = "选择备份保存目录",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "选择一个便于查找的文件夹保存备份。使用默认应用目录也可继续，稍后可在设置中修改。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = CrateColors.CreamCard,
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (selectedTreeUri == null) "默认备份目录" else "已选择备份目录",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = selectedTreeUri?.let { tree ->
                                    runCatching {
                                        DocumentFile.fromTreeUri(context, Uri.parse(tree))?.name
                                    }.getOrNull() ?: Uri.decode(tree.substringAfterLast('/'))
                                } ?: uiState.settings.backupDirPath.ifBlank {
                                    "默认应用专属目录（无需额外授权）"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.size(10.dp))
                        CartoonButton(
                            text = "选择目录",
                            leadingIcon = Icons.Rounded.FolderOpen,
                            containerColor = CrateColors.KraftPaperSurface,
                            onClick = { directoryPicker.launch(selectedTreeUri?.let(Uri::parse)) }
                        )
                    }
                }

                if (directoryError != null) {
                    Text(
                        text = directoryError.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (selectedTreeUri != null) {
                    CartoonButton(
                        text = "改用默认目录",
                        containerColor = CrateColors.KraftPaperSurface,
                        onClick = { selectedTreeUri = null; directoryError = null }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CartoonButton(
                        text = "上一步",
                        leadingIcon = Icons.AutoMirrored.Rounded.ArrowBack,
                        containerColor = CrateColors.KraftPaperSurface,
                        modifier = Modifier.weight(0.42f),
                        onClick = { currentStep = 2 }
                    )
                    CartoonButton(
                        text = "下一步",
                        leadingIcon = Icons.AutoMirrored.Rounded.ArrowForward,
                        containerColor = CrateColors.TapeAmber,
                        modifier = Modifier.weight(0.58f),
                        onClick = { currentStep = 4 }
                    )
                }
            }

            else -> {
                // 第 4 步（可选）：后台守护与夜间自动备份。
                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = CrateColors.KraftPaperSurface,
                    contentPadding = PaddingValues(16.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "后台守护与定时备份（可选）",
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Text(
                            text = "防止大文件备份与夜间自动备份被系统省电策略中断，你也可以直接跳过，后续随时在「设置」中开启。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // 一键忽略电池优化白名单。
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
                                text = "忽略电池优化白名单",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                            )
                            Text(
                                text = if (uiState.batteryOptimizationIgnored) "已加入系统白名单" else "允许后台持续运行大文件打包",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.size(8.dp))
                        CartoonButton(
                            text = if (uiState.batteryOptimizationIgnored) "已开启" else "去设置",
                            leadingIcon = Icons.Rounded.BatteryChargingFull,
                            enabled = !uiState.batteryOptimizationIgnored,
                            containerColor = CrateColors.StampGreenLight,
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

                // 开启后台保活通知开关。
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
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.NotificationsActive,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Column {
                                Text(
                                    text = "开启后台保活通知",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                                )
                                Text(
                                    text = "显示静音守护通知，降低后台被清理概率",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Switch(checked = keepAliveChecked, onCheckedChange = { keepAliveChecked = it })
                    }
                }

                // 开启夜间自动增量备份开关。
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
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Schedule,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Column {
                                Text(
                                    text = "开启夜间自动增量备份",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                                )
                                Text(
                                    text = "夜间充电连 Wi-Fi 时自动静默增量备份",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Switch(checked = autoScheduleChecked, onCheckedChange = { autoScheduleChecked = it })
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CartoonButton(
                        text = "跳过并进入",
                        containerColor = CrateColors.KraftPaperSurface,
                        modifier = Modifier.weight(0.45f),
                        onClick = {
                            onCompleteOobe(
                                selectedMode,
                                uiState.settings.backupDirPath.ifBlank { null },
                                selectedTreeUri,
                                selectedTheme,
                                false,
                                false
                            )
                        }
                    )
                    CartoonButton(
                        text = "完成设置",
                        leadingIcon = Icons.Rounded.CheckCircle,
                        containerColor = CrateColors.TapeAmber,
                        modifier = Modifier.weight(0.55f),
                        onClick = {
                            onCompleteOobe(
                                selectedMode,
                                uiState.settings.backupDirPath.ifBlank { null },
                                selectedTreeUri,
                                selectedTheme,
                                keepAliveChecked,
                                autoScheduleChecked
                            )
                        }
                    )
                }
            }
        }
    }
}

/**
 * OOBE 引导页通用单选卡片（同时用于主题选择与三模式选择）。
 */
@Composable
private fun OobeOptionCard(
    title: String,
    badgeText: String,
    badgePositive: Boolean,
    description: String,
    selected: Boolean,
    icon: ImageVector,
    onClick: () -> Unit
) {
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = if (selected) CrateColors.CardboardLight.copy(alpha = 0.42f) else CrateColors.CreamCard,
        borderColor = CrateColors.InkOutline,
        onClick = onClick,
        contentPadding = PaddingValues(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(26.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = FontWeight.ExtraBold
                        )
                    )
                    CartoonChip(
                        text = badgeText,
                        containerColor = if (badgePositive) {
                            CrateColors.StampGreenLight
                        } else {
                            CrateColors.KraftPaperDeep
                        },
                        contentColor = if (badgePositive) {
                            CrateColors.StampGreen
                        } else {
                            CrateColors.InkSecondary
                        }
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                imageVector = if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = if (selected) "已选中" else "未选中",
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}
