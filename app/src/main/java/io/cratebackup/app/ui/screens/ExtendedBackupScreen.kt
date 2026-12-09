package io.cratebackup.app.ui.screens

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.PassphraseDialog
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.viewmodel.CrateBackupUiState

/**
 * 备份流程第 2 步：选择扩展数据（可选），与应用统一打包进同一个备份批次。
 *
 * 勾选联系人、短信或通话记录时自动申请对应运行时权限；底部常驻汇总条展示
 * 「已选 X 个应用 + Y 项扩展数据」与「开始打包」主按钮。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onNavigateBack 返回第 1 步应用选择页回调。
 * @param onToggleExtendedType 切换单个扩展数据项勾选状态回调。
 * @param onConfirmStartBackup 确认启动统一打包并跳转 2.5D 打包舞台回调。
 */
@Composable
fun ExtendedBackupScreen(
    uiState: CrateBackupUiState,
    onNavigateBack: () -> Unit,
    onToggleExtendedType: (ExtendedDataType) -> Unit,
    onConfirmStartBackup: (passphraseOverride: String?) -> Unit
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current

    var showPassphrasePrompt by remember { mutableStateOf(false) }
    var pendingToggleAfterPerm by remember { mutableStateOf<ExtendedDataType?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val target = pendingToggleAfterPerm
        pendingToggleAfterPerm = null
        if (target != null && target !in uiState.selectedExtendedTypes) {
            onToggleExtendedType(target)
        }
    }

    fun permissionsFor(type: ExtendedDataType): Array<String> = when (type) {
        ExtendedDataType.CONTACTS -> arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)
        ExtendedDataType.SMS -> arrayOf(Manifest.permission.READ_SMS)
        ExtendedDataType.CALL_LOGS -> arrayOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)
        ExtendedDataType.WIFI_CONFIG, ExtendedDataType.LAUNCHER_LAYOUT -> emptyArray()
    }

    if (showPassphrasePrompt) {
        PassphraseDialog(
            title = "输入本次备份密码",
            subtitle = "已开启密码保护且未保存默认密码，请输入本次归档密码。",
            confirmLabel = "开始打包",
            onDismiss = { showPassphrasePrompt = false },
            onConfirm = { passphrase ->
                showPassphrasePrompt = false
                onConfirmStartBackup(passphrase)
            }
        )
    }

    val selectedAppCount = uiState.selectedPackages.size
    val selectedExtCount = uiState.selectedExtendedTypes.size
    val canStartBackup = selectedAppCount > 0 || selectedExtCount > 0

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background)
            .statusBarsPadding()
    ) {
        // 顶部栏：返回 + 标题 + 已选应用胶囊。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onNavigateBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回应用选择",
                    tint = scheme.onBackground
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "选择扩展数据（可选）",
                    style = MaterialTheme.typography.titleLarge.copy(
                        color = scheme.onBackground,
                        fontWeight = FontWeight.Black
                    )
                )
                Text(
                    text = "将与所选应用打包在同一次备份批次中，支持增量与局域网/云端传输",
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant
                )
            }
            CartoonChip(
                text = "已选 $selectedAppCount 个应用",
                containerColor = CrateColors.KraftPaperSurface,
                modifier = Modifier.padding(end = 6.dp)
            )
        }

        // 5 项扩展数据勾选清单。
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ExtendedDataType.entries.forEach { type ->
                val checked = type in uiState.selectedExtendedTypes
                val icon = when (type) {
                    ExtendedDataType.CONTACTS -> Icons.Rounded.Contacts
                    ExtendedDataType.SMS -> Icons.Rounded.Sms
                    ExtendedDataType.CALL_LOGS -> Icons.Rounded.Call
                    ExtendedDataType.WIFI_CONFIG -> Icons.Rounded.Wifi
                    ExtendedDataType.LAUNCHER_LAYOUT -> Icons.Rounded.Dashboard
                }
                val desc = when (type) {
                    ExtendedDataType.CONTACTS -> "备份通讯录联系人姓名与号码"
                    ExtendedDataType.SMS -> "导出短信内容留档"
                    ExtendedDataType.CALL_LOGS -> "备份通话记录明细"
                    ExtendedDataType.WIFI_CONFIG -> "备份已保存的 Wi-Fi 名称与密码"
                    ExtendedDataType.LAUNCHER_LAYOUT -> "备份系统桌面图标排列与小组件布局"
                }

                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = if (checked) CrateColors.CardboardLight.copy(alpha = 0.38f) else CrateColors.CreamCard,
                    onClick = {
                        if (checked) {
                            onToggleExtendedType(type)
                        } else {
                            val perms = permissionsFor(type)
                            if (perms.isNotEmpty()) {
                                pendingToggleAfterPerm = type
                                permissionLauncher.launch(perms)
                            } else {
                                onToggleExtendedType(type)
                            }
                        }
                    },
                    contentPadding = PaddingValues(13.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(icon, contentDescription = null, tint = scheme.primary)
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = type.label,
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                                    )
                                    if (type.requiresRoot) {
                                        CartoonChip(
                                            text = if (uiState.rootAvailable) "需 Root · 可用" else "需 Root",
                                            containerColor = if (uiState.rootAvailable) {
                                                CrateColors.StampGreenLight
                                            } else {
                                                CrateColors.KraftPaperDeep
                                            }
                                        )
                                    }
                                }
                                Text(
                                    text = desc,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = scheme.onSurfaceVariant
                                )
                            }
                        }
                        Icon(
                            imageVector = if (checked) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                            contentDescription = if (checked) "已勾选" else "未勾选",
                            tint = if (checked) scheme.primary else scheme.outline,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
        }

        // 底部常驻汇总条与「开始打包」主行动按钮。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(scheme.surfaceContainer)
                .then(if (isMd3) Modifier else Modifier.border(1.5.dp, semantics.borderColor))
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "已选 $selectedAppCount 个应用 + $selectedExtCount 项扩展数据",
                    style = MaterialTheme.typography.titleMedium.copy(
                        color = scheme.onSurface,
                        fontWeight = FontWeight.ExtraBold
                    )
                )
                CartoonButton(
                    text = if (canStartBackup) {
                        "开始打包 (${selectedAppCount + selectedExtCount} 项)"
                    } else {
                        "请至少选择 1 个应用或 1 项扩展数据"
                    },
                    leadingIcon = Icons.Rounded.Inventory2,
                    enabled = canStartBackup,
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val needsPassphrase = uiState.settings.encryptionEnabled &&
                            uiState.settings.defaultPassphrase.isBlank()
                        if (needsPassphrase) {
                            showPassphrasePrompt = true
                        } else {
                            onConfirmStartBackup(null)
                        }
                    }
                )
                Spacer(modifier = Modifier.size(2.dp))
            }
        }
    }
}
