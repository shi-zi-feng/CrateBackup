package io.cratebackup.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.RestoreStage
import io.cratebackup.app.domain.RestoreUiState
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.PassphraseDialog
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.components.formatTimestamp
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.viewmodel.CrateBackupUiState

/**
 * 待执行口令输入的操作类型。
 */
private enum class PendingVaultAction {
    VERIFY,
    RESTORE
}

/**
 * 纸箱仓库（归档管理与恢复）界面。
 *
 * 展示本地全部已打包的 `.tar.zst` / `.cbak` 纸箱归档，支持：
 * - 实时恢复进度横幅展示。
 * - 分身空间（`userLabel`）、系统应用（`系统`）与完整数据保登录态（`含完整数据·保登录态`）徽章展示。
 * - 一键 BLAKE3 完整性校验（含加密口令输入支持）。
 * - 一键还原（Root/私有数据归档弹出还原说明确认提示，告知将恢复 APK + CE/DE 私有数据 + UID/SELinux 权限以保留登录态）。
 * - 删除归档二次确认弹窗。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onRefreshArchives 刷新归档列表回调。
 * @param onVerifyArchive 执行 BLAKE3 校验回调。
 * @param onRestoreArchive 执行归档恢复回调。
 * @param onDeleteArchive 删除指定归档回调。
 */
@Composable
fun ArchiveVaultScreen(
    uiState: CrateBackupUiState,
    onRefreshArchives: () -> Unit,
    onVerifyArchive: (ArchiveRecord, String?) -> Unit,
    onRestoreArchive: (ArchiveRecord, String?) -> Unit,
    onDeleteArchive: (ArchiveRecord) -> Unit
) {
    var pendingArchive by remember { mutableStateOf<ArchiveRecord?>(null) }
    var pendingAction by remember { mutableStateOf<PendingVaultAction?>(null) }
    var restoreConfirmTarget by remember { mutableStateOf<ArchiveRecord?>(null) }
    var deleteConfirmTarget by remember { mutableStateOf<ArchiveRecord?>(null) }

    // Root / 私有数据归档还原前的保登录态说明确认弹窗。
    val restoreHintTarget = restoreConfirmTarget
    if (restoreHintTarget != null) {
        AlertDialog(
            onDismissRequest = { restoreConfirmTarget = null },
            containerColor = CrateColors.CreamCard,
            shape = RoundedCornerShape(22.dp),
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Restore,
                    contentDescription = null,
                    tint = CrateColors.StampGreen
                )
            },
            title = {
                Text(
                    text = "确认完整还原归档？",
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                val spaceText = if (restoreHintTarget.userId != 0) {
                    "目标空间：${restoreHintTarget.userLabel}（user ${restoreHintTarget.userId}）\n"
                } else {
                    ""
                }
                Text(
                    text = "${spaceText}将通过 Root 权限依次还原「${restoreHintTarget.appName}」的 APK、CE/DE 私有数据目录（/data/user 与 /data/user_de）、外部数据，并自动修复 Linux UID/GID 与 SELinux 上下文及运行时权限，以尽可能保留登录状态与本地存档。",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                CartoonButton(
                    text = "开始还原",
                    containerColor = CrateColors.TapeAmber,
                    onClick = {
                        restoreConfirmTarget = null
                        if (restoreHintTarget.encrypted && uiState.settings.defaultPassphrase.isBlank()) {
                            pendingArchive = restoreHintTarget
                            pendingAction = PendingVaultAction.RESTORE
                        } else {
                            onRestoreArchive(restoreHintTarget, null)
                        }
                    }
                )
            },
            dismissButton = {
                CartoonButton(
                    text = "取消",
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = { restoreConfirmTarget = null }
                )
            }
        )
    }

    // 加密归档口令输入弹窗。
    val targetForPassphrase = pendingArchive
    val actionForPassphrase = pendingAction
    if (targetForPassphrase != null && actionForPassphrase != null) {
        PassphraseDialog(
            title = if (actionForPassphrase == PendingVaultAction.RESTORE) {
                "输入解密口令以还原"
            } else {
                "输入解密口令以校验"
            },
            subtitle = "归档「${targetForPassphrase.appName}」已启用 ChaCha20-Poly1305 加密。",
            confirmLabel = if (actionForPassphrase == PendingVaultAction.RESTORE) "开始还原" else "开始校验",
            onDismiss = {
                pendingArchive = null
                pendingAction = null
            },
            onConfirm = { passphrase ->
                pendingArchive = null
                pendingAction = null
                when (actionForPassphrase) {
                    PendingVaultAction.VERIFY -> onVerifyArchive(targetForPassphrase, passphrase)
                    PendingVaultAction.RESTORE -> onRestoreArchive(targetForPassphrase, passphrase)
                }
            }
        )
    }

    // 删除归档二次确认弹窗。
    val deleteTarget = deleteConfirmTarget
    if (deleteTarget != null) {
        AlertDialog(
            onDismissRequest = { deleteConfirmTarget = null },
            containerColor = CrateColors.CreamCard,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    text = "确认删除此纸箱归档？",
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Text(
                    text = "将永久删除「${deleteTarget.appName} v${deleteTarget.versionName}」的备份文件（${formatBytes(deleteTarget.archiveSizeBytes)}），操作不可撤销。",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                CartoonButton(
                    text = "确认删除",
                    containerColor = CrateColors.DangerRed,
                    contentColor = Color.White,
                    onClick = {
                        deleteConfirmTarget = null
                        onDeleteArchive(deleteTarget)
                    }
                )
            },
            dismissButton = {
                CartoonButton(
                    text = "取消",
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = { deleteConfirmTarget = null }
                )
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CrateColors.KraftPaperLight)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 顶部标题与刷新按钮。
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "纸箱仓库",
                    style = MaterialTheme.typography.headlineMedium
                )
                CartoonChip(
                    text = "${uiState.archives.size} 个归档",
                    containerColor = CrateColors.KraftPaperSurface
                )
            }
            IconButton(onClick = onRefreshArchives) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "刷新仓库",
                    tint = CrateColors.InkOutline
                )
            }
        }

        // 实时恢复进度横幅。
        if (uiState.restoreState.stage != RestoreStage.IDLE) {
            RestoreProgressBanner(restoreState = uiState.restoreState)
        }

        // 归档列表或空状态卡片。
        if (uiState.archives.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                CartoonCard(
                    containerColor = CrateColors.KraftPaperSurface,
                    contentPadding = PaddingValues(24.dp)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Inventory2,
                            contentDescription = null,
                            tint = CrateColors.CardboardDark,
                            modifier = Modifier.size(48.dp)
                        )
                        Text(
                            text = "纸箱仓库空空如也",
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = "前往「打包工坊」勾选应用并开始打包，归档会自动入库到这里。",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 12.dp)
            ) {
                items(
                    items = uiState.archives,
                    key = { it.id }
                ) { archive ->
                    ArchiveCrateCard(
                        archive = archive,
                        isRestoringThis = uiState.restoreState.stage == RestoreStage.RESTORING &&
                            uiState.restoreState.targetArchiveId == archive.id,
                        onVerifyClick = {
                            if (archive.encrypted && uiState.settings.defaultPassphrase.isBlank()) {
                                pendingArchive = archive
                                pendingAction = PendingVaultAction.VERIFY
                            } else {
                                onVerifyArchive(archive, null)
                            }
                        },
                        onRestoreClick = {
                            if (archive.backupMode == BackupMode.ROOT || archive.includesPrivateData) {
                                restoreConfirmTarget = archive
                            } else if (archive.encrypted && uiState.settings.defaultPassphrase.isBlank()) {
                                pendingArchive = archive
                                pendingAction = PendingVaultAction.RESTORE
                            } else {
                                onRestoreArchive(archive, null)
                            }
                        },
                        onDeleteClick = { deleteConfirmTarget = archive }
                    )
                }
            }
        }
    }
}

/**
 * 顶部实时恢复进度状态横幅。
 *
 * @param restoreState 当前恢复流程状态。
 */
@Composable
private fun RestoreProgressBanner(restoreState: RestoreUiState) {
    val bg = when (restoreState.stage) {
        RestoreStage.RESTORING -> CrateColors.AcrylicCyan.copy(alpha = 0.25f)
        RestoreStage.SUCCESS -> CrateColors.StampGreenLight
        RestoreStage.FAILED -> CrateColors.DangerRedLight
        RestoreStage.IDLE -> CrateColors.KraftPaperSurface
    }
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = bg,
        contentPadding = PaddingValues(12.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = restoreState.message.ifBlank {
                        when (restoreState.stage) {
                            RestoreStage.RESTORING -> "正在拆箱还原..."
                            RestoreStage.SUCCESS -> "归档还原完成"
                            RestoreStage.FAILED -> "还原失败"
                            RestoreStage.IDLE -> ""
                        }
                    },
                    style = MaterialTheme.typography.titleMedium
                )
                if (restoreState.stage == RestoreStage.RESTORING) {
                    Text(
                        text = "${(restoreState.progressFraction.coerceIn(0f, 1f) * 100).toInt()}%",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
            if (restoreState.stage == RestoreStage.RESTORING) {
                LinearProgressIndicator(
                    progress = { restoreState.progressFraction.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = CrateColors.CardboardDark,
                    trackColor = CrateColors.KraftPaperDeep
                )
            }
        }
    }
}

/**
 * 单个纸箱归档展示与操作卡片。
 *
 * @param archive 归档元数据记录。
 * @param isRestoringThis 当前是否正在还原该归档。
 * @param onVerifyClick 点击 BLAKE3 校验按钮回调。
 * @param onRestoreClick 点击一键还原按钮回调。
 * @param onDeleteClick 点击删除归档按钮回调。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArchiveCrateCard(
    archive: ArchiveRecord,
    isRestoringThis: Boolean,
    onVerifyClick: () -> Unit,
    onRestoreClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = CrateColors.CreamCard,
        contentPadding = PaddingValues(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // 头部：应用图标 + 名称/版本/时间 + 删除按钮。
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AppIconImage(
                    packageName = archive.packageName,
                    contentDescription = archive.appName,
                    size = 46.dp
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = archive.appName,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "v${archive.versionName} · ${formatBytes(archive.archiveSizeBytes)} · ${formatTimestamp(archive.createdAtEpochMs)}",
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = onDeleteClick) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "删除归档",
                        tint = CrateColors.DangerRed
                    )
                }
            }

            // 标签流式换行区域：分身空间、系统应用、保登录态、模式、压缩档位、加密锁、BLAKE3 状态。
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (archive.userId != 0) {
                    CartoonChip(
                        text = archive.userLabel,
                        containerColor = CrateColors.AcrylicViolet.copy(alpha = 0.25f)
                    )
                }
                if (archive.isSystemApp) {
                    CartoonChip(
                        text = "系统",
                        containerColor = CrateColors.KraftPaperDeep,
                        contentColor = CrateColors.InkSecondary
                    )
                }
                if (archive.includesPrivateData && archive.preservesLoginMeta) {
                    CartoonChip(
                        text = "含完整数据·保登录态",
                        containerColor = CrateColors.StampGreenLight,
                        contentColor = CrateColors.StampGreen
                    )
                }
                CartoonChip(
                    text = if (archive.backupMode == BackupMode.ROOT) "Root 全量" else "无 Root",
                    containerColor = if (archive.backupMode == BackupMode.ROOT) {
                        CrateColors.StampGreenLight
                    } else {
                        CrateColors.TapeAmber.copy(alpha = 0.4f)
                    }
                )
                CartoonChip(
                    text = archive.compressionLevel.label,
                    containerColor = CrateColors.KraftPaperSurface
                )
                if (archive.encrypted) {
                    CartoonChip(
                        text = "已加密",
                        icon = Icons.Rounded.Lock,
                        containerColor = CrateColors.AcrylicCyan.copy(alpha = 0.32f)
                    )
                }
                VerifyStatusBadge(state = archive.verifiedState)
            }

            // 操作按钮行：BLAKE3 完整性校验 + 一键还原。
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CartoonButton(
                    text = if (archive.verifiedState == VerifyState.VERIFYING) "校验中..." else "BLAKE3 校验",
                    leadingIcon = Icons.Rounded.Verified,
                    enabled = archive.verifiedState != VerifyState.VERIFYING && !isRestoringThis,
                    containerColor = CrateColors.KraftPaperSurface,
                    modifier = Modifier.weight(1f),
                    onClick = onVerifyClick
                )
                CartoonButton(
                    text = if (isRestoringThis) "还原中..." else "一键还原",
                    leadingIcon = Icons.Rounded.Restore,
                    enabled = !isRestoringThis,
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.weight(1f),
                    onClick = onRestoreClick
                )
            }
        }
    }
}

/**
 * 归档 BLAKE3 校验状态徽章。
 *
 * @param state 校验状态枚举。
 */
@Composable
private fun VerifyStatusBadge(state: VerifyState) {
    when (state) {
        VerifyState.UNKNOWN -> {
            CartoonChip(
                text = "未校验",
                containerColor = CrateColors.KraftPaperDeep
            )
        }

        VerifyState.VERIFYING -> {
            CartoonChip(
                text = "校验中...",
                containerColor = CrateColors.AcrylicCyan.copy(alpha = 0.35f)
            )
        }

        VerifyState.VALID -> {
            CartoonChip(
                text = "BLAKE3 完好",
                icon = Icons.Rounded.Verified,
                containerColor = CrateColors.StampGreenLight,
                contentColor = CrateColors.StampGreen
            )
        }

        VerifyState.CORRUPTED -> {
            CartoonChip(
                text = "校验异常",
                icon = Icons.Rounded.ErrorOutline,
                containerColor = CrateColors.DangerRedLight,
                contentColor = CrateColors.DangerRed
            )
        }
    }
}
