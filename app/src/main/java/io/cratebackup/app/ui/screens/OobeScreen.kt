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
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import io.cratebackup.app.ui.animation.CartoonBoxMascot
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.viewmodel.CrateBackupUiState

/**
 * 首次启动两步式 OOBE 引导页。
 *
 * - **第 1 步（1/2 视觉主题）**：展示卡通纸箱吉祥物与双主题预览卡片（`卡通纸箱工坊` / `Material Design 3`），
 *   点击任意卡片立即调用 [onUpdateThemeStyle] 实时热切换整个引导页皮肤。
 * - **第 2 步（2/2 运行模式与目录）**：选择 Root 全量模式或无 Root 轻享模式（实时检测 Root 状态）及可选 SAF 备份目录，
 *   支持返回上一步或点击「进入 CrateBackup」完成引导。
 *
 * @param uiState 当前全局 UI 状态。
 * @param onUpdateThemeStyle 实时切换界面主题风格回调。
 * @param onCheckRoot 重新检测设备 Root 权限回调。
 * @param onCompleteOobe 完成引导进入主界面回调。
 */
@Composable
fun OobeScreen(
    uiState: CrateBackupUiState,
    onUpdateThemeStyle: (AppThemeStyle) -> Unit,
    onCheckRoot: () -> Unit,
    onCompleteOobe: (mode: BackupMode, customDirPath: String?, treeUri: String?, themeStyle: AppThemeStyle) -> Unit
) {
    val context = LocalContext.current
    var currentStep by rememberSaveable { mutableIntStateOf(1) }
    var selectedMode by remember(uiState.rootAvailable) {
        mutableStateOf(if (uiState.rootAvailable) BackupMode.ROOT else BackupMode.NON_ROOT)
    }
    var selectedTreeUri by remember { mutableStateOf(uiState.settings.backupDirTreeUri) }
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
            }
            selectedTreeUri = uri.toString()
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
                text = if (currentStep == 1) "步骤 1 / 2 · 视觉主题" else "步骤 2 / 2 · 模式与目录",
                containerColor = CrateColors.TapeAmber
            )
        }

        if (currentStep == 1) {
            // 步骤 1：吉祥物欢迎卡 + 双主题实时切换选择器。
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
                            .height(168.dp)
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

            Text(
                text = "提示：进入应用后可随时在「设置 -> 界面主题风格」中自由切换。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(4.dp))

            CartoonButton(
                text = "下一步",
                leadingIcon = Icons.AutoMirrored.Rounded.ArrowForward,
                containerColor = CrateColors.TapeAmber,
                modifier = Modifier.fillMaxWidth(),
                onClick = { currentStep = 2 }
            )
        } else {
            // 步骤 2：Root / 无 Root 运行模式与 SAF 目录选择。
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
                    text = if (uiState.rootAvailable) "已检测到 Root" else "未检测到 Root · 重试",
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
                    icon = Icons.Rounded.Refresh,
                    onClick = onCheckRoot
                )
            }

            OobeOptionCard(
                title = "Root 全量模式",
                badgeText = if (uiState.rootAvailable) "设备可用" else "需 Root 授权",
                badgePositive = uiState.rootAvailable,
                description = "完整备份应用本体、应用数据与登录状态、分身空间与扩展资源，还原后保留本地存档。",
                selected = selectedMode == BackupMode.ROOT,
                icon = Icons.Rounded.AdminPanelSettings,
                onClick = { selectedMode = BackupMode.ROOT }
            )

            OobeOptionCard(
                title = "无 Root 轻享模式",
                badgeText = "零门槛推荐",
                badgePositive = true,
                description = "无需 Root 权限，备份应用安装包与可读外部文件，还原时拉起系统安全安装器。",
                selected = selectedMode == BackupMode.NON_ROOT,
                icon = Icons.Rounded.VerifiedUser,
                onClick = { selectedMode = BackupMode.NON_ROOT }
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
                            text = "备份存放目录（可选）",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = selectedTreeUri ?: uiState.settings.backupDirPath.ifBlank {
                                "默认应用私有外部目录（无需额外授权）"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.size(10.dp))
                    CartoonButton(
                        text = "选择目录",
                        leadingIcon = Icons.Rounded.FolderOpen,
                        containerColor = CrateColors.KraftPaperSurface,
                        onClick = { directoryPicker.launch(null) }
                    )
                }
            }

            Text(
                text = "提示：模式与目录均可在「设置」中随时调整。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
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
                    text = "进入 CrateBackup",
                    leadingIcon = Icons.Rounded.Palette,
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.weight(0.58f),
                    onClick = {
                        onCompleteOobe(
                            selectedMode,
                            uiState.settings.backupDirPath.ifBlank { null },
                            selectedTreeUri,
                            selectedTheme
                        )
                    }
                )
            }
        }
    }
}

/**
 * OOBE 引导页通用单选卡片（同时用于主题选择与模式选择）。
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
