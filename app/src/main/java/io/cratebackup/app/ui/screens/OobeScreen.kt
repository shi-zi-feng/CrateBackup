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
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.ui.animation.CartoonBoxMascot
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.viewmodel.CrateBackupUiState

/**
 * 首次启动 OOBE 引导页。
 *
 * 展示卡通瓦楞纸箱工坊吉祥物预览，引导用户选择 Root 全量模式或无 Root 轻享模式，
 * 可选通过系统 SAF 选择外部备份目录，并在底部提示“可随时在设置中切换模式”。
 *
 * @param uiState 当前全局 UI 状态。
 * @param onCheckRoot 重新检测设备 Root 权限回调。
 * @param onCompleteOobe 完成引导进入工坊回调。
 */
@Composable
fun OobeScreen(
    uiState: CrateBackupUiState,
    onCheckRoot: () -> Unit,
    onCompleteOobe: (mode: BackupMode, customDirPath: String?, treeUri: String?) -> Unit
) {
    val context = LocalContext.current
    var selectedMode by remember(uiState.rootAvailable) {
        mutableStateOf(if (uiState.rootAvailable) BackupMode.ROOT else BackupMode.NON_ROOT)
    }
    var selectedTreeUri by remember { mutableStateOf(uiState.settings.backupDirTreeUri) }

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
            .background(CrateColors.KraftPaperLight)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 顶部吉祥物与欢迎标题。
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
                        .height(175.dp)
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "欢迎来到 CrateBackup",
                    style = MaterialTheme.typography.headlineMedium
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "高级备份 · Rust 极速打包工坊（zstd + BLAKE3 + ChaCha20）",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        // 模式选择区标题与实时 Root 检测刷新按钮。
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "选择打包模式",
                style = MaterialTheme.typography.titleLarge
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

        // Root 全量模式卡片。
        ModeOptionCard(
            title = "Root 全量模式",
            badgeText = if (uiState.rootAvailable) "设备可用" else "需 Root 授权",
            badgePositive = uiState.rootAvailable,
            description = "完整打包 APK、/data/data 私有应用数据与 OBB 扩展包，还原后保留登录态与本地存档。",
            selected = selectedMode == BackupMode.ROOT,
            icon = Icons.Rounded.AdminPanelSettings,
            onClick = { selectedMode = BackupMode.ROOT }
        )

        // 无 Root 轻享模式卡片。
        ModeOptionCard(
            title = "无 Root 轻享模式",
            badgeText = "零门槛推荐",
            badgePositive = true,
            description = "无需 Root 权限，打包主 APK、Split APK 与可读外部数据，还原时拉起系统安全安装器。",
            selected = selectedMode == BackupMode.NON_ROOT,
            icon = Icons.Rounded.VerifiedUser,
            onClick = { selectedMode = BackupMode.NON_ROOT }
        )

        // 可选 SAF 备份目录选择卡片。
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
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = selectedTreeUri ?: uiState.settings.backupDirPath.ifBlank {
                            "默认应用私有外部目录（无需额外授权）"
                        },
                        style = MaterialTheme.typography.bodyMedium,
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
            text = "提示：无论现在选择哪种模式，进入应用后都可随时在「设置」中自由切换。",
            style = MaterialTheme.typography.bodyMedium
        )

        Spacer(modifier = Modifier.height(2.dp))

        // 进入工坊主行动按钮。
        CartoonButton(
            text = "进入工坊",
            leadingIcon = Icons.Rounded.Inventory2,
            containerColor = CrateColors.TapeAmber,
            contentColor = CrateColors.InkOutline,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                onCompleteOobe(
                    selectedMode,
                    uiState.settings.backupDirPath.ifBlank { null },
                    selectedTreeUri
                )
            }
        )
    }
}

/**
 * 单个备份模式选择卡片。
 *
 * @param title 模式标题。
 * @param badgeText 状态徽章文本。
 * @param badgePositive 状态徽章是否为正向绿色。
 * @param description 模式能力说明。
 * @param selected 当前是否选中。
 * @param icon 前置图标。
 * @param onClick 选中回调。
 */
@Composable
private fun ModeOptionCard(
    title: String,
    badgeText: String,
    badgePositive: Boolean,
    description: String,
    selected: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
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
                tint = CrateColors.InkOutline,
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
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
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
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Icon(
                imageVector = if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = if (selected) "已选中" else "未选中",
                tint = if (selected) CrateColors.StampGreen else CrateColors.InkMuted,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}
