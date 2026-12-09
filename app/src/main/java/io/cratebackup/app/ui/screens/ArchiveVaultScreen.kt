package io.cratebackup.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSession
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 将时间戳格式化为按日期分组的区块标题（当天自动附加「今天 · 」前缀）。
 *
 * @param epochMs 毫秒级时间戳。
 * @return 例如 `"今天 · 2026-12-09"` 或 `"2026-12-08"`。
 */
internal fun formatDateSectionHeader(epochMs: Long): String {
    val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    val dayStr = if (epochMs > 0L) fmt.format(Date(epochMs)) else "未知日期"
    val todayStr = fmt.format(Date())
    return if (dayStr == todayStr) "今天 · $dayStr" else dayStr
}

/**
 * 纸箱仓库（按备份批次分组）界面。
 *
 * 以清爽的 **备份批次卡片（[BackupSession]）** 呈现历史打包记录：
 * - 每张卡片展示批次标题/时间、应用图标预览、应用数量、归档总大小、Root/无Root 标识与加密徽章。
 * - 点击批次卡片或「查看并恢复」进入竖版恢复应用选择页（默认全选该批次所有应用）。
 * - 支持对整批次一键执行 BLAKE3 完整性校验或删除整个批次。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onRefreshArchives 刷新本地归档列表回调。
 * @param onOpenSession 打开指定批次进入竖版恢复选择页回调。
 * @param onVerifySession 对指定批次全部归档执行 BLAKE3 校验回调。
 * @param onDeleteSession 删除指定批次全部归档回调。
 */
@Composable
fun ArchiveVaultScreen(
    uiState: CrateBackupUiState,
    onRefreshArchives: () -> Unit,
    onOpenSession: (sessionId: String) -> Unit,
    onVerifySession: (sessionId: String, passphrase: String?) -> Unit,
    onDeleteSession: (sessionId: String) -> Unit
) {
    var pendingVerifySession by remember { mutableStateOf<BackupSession?>(null) }
    var deleteConfirmSession by remember { mutableStateOf<BackupSession?>(null) }

    // 加密批次校验口令弹窗。
    val verifyTarget = pendingVerifySession
    if (verifyTarget != null) {
        PassphraseDialog(
            title = "输入备份密码以校验",
            subtitle = "批次「${verifyTarget.label}」包含 ${verifyTarget.encryptedCount} 个密码保护归档，请输入密码。",
            confirmLabel = "开始完整性校验",
            onDismiss = { pendingVerifySession = null },
            onConfirm = { passphrase ->
                pendingVerifySession = null
                onVerifySession(verifyTarget.sessionId, passphrase)
            }
        )
    }

    // 删除批次二次确认弹窗。
    val deleteTarget = deleteConfirmSession
    if (deleteTarget != null) {
        AlertDialog(
            onDismissRequest = { deleteConfirmSession = null },
            containerColor = CrateColors.CreamCard,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    text = "确认删除此备份批次？",
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Text(
                text = "将永久删除「${deleteTarget.label}」内的 ${deleteTarget.archives.size} 个归档文件及 ${deleteTarget.failedApps.size} 条失败记录（共 ${formatBytes(deleteTarget.totalSizeBytes)}），操作不可撤销。",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                CartoonButton(
                    text = "确认删除",
                    containerColor = CrateColors.DangerRed,
                    contentColor = Color.White,
                    onClick = {
                        deleteConfirmSession = null
                        onDeleteSession(deleteTarget.sessionId)
                    }
                )
            },
            dismissButton = {
                CartoonButton(
                    text = "取消",
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = { deleteConfirmSession = null }
                )
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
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
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                CartoonChip(
                    text = "${uiState.backupSessions.size} 个批次",
                    containerColor = CrateColors.KraftPaperSurface
                )
            }
            IconButton(onClick = onRefreshArchives) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "刷新仓库",
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }
        }

        // 备份批次列表或空状态卡片。
        if (uiState.backupSessions.isEmpty()) {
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
                            text = "前往「首页」点击「开始备份」挑选应用并打包，归档批次会自动入库到这里。",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        } else {
            val sessionsByDate = remember(uiState.backupSessions) {
                uiState.backupSessions.groupBy { formatDateSectionHeader(it.createdAtEpochMs) }
            }
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 12.dp)
            ) {
                sessionsByDate.forEach { (dateHeader, daySessions) ->
                    item(key = "date_hdr_$dateHeader") {
                        Text(
                            text = dateHeader,
                            style = MaterialTheme.typography.titleMedium.copy(
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.ExtraBold
                            ),
                            modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
                        )
                    }
                    items(
                        items = daySessions,
                        key = { it.sessionId }
                    ) { session ->
                        BackupSessionCard(
                            session = session,
                            onOpenClick = { onOpenSession(session.sessionId) },
                            onVerifyClick = {
                                if (session.encryptedCount > 0 && uiState.settings.defaultPassphrase.isBlank()) {
                                    pendingVerifySession = session
                                } else {
                                    onVerifySession(session.sessionId, null)
                                }
                            },
                            onDeleteClick = { deleteConfirmSession = session }
                        )
                    }
                }
            }
        }
    }
}

/**
 * 单个备份批次展示与操作卡片。
 *
 * @param session 备份批次聚合模型。
 * @param onOpenClick 点击打开批次进入恢复应用选择页回调。
 * @param onVerifyClick 点击批量 BLAKE3 校验回调。
 * @param onDeleteClick 点击删除批次回调。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BackupSessionCard(
    session: BackupSession,
    onOpenClick: () -> Unit,
    onVerifyClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val verifiedValidCount = remember(session.archives) {
        session.archives.count { it.verifiedState == VerifyState.VALID }
    }
    val verifyingAny = remember(session.archives) {
        session.archives.any { it.verifiedState == VerifyState.VERIFYING }
    }
    val hasLockedArchive = remember(session.archives) {
        session.archives.any { it.isLocked }
    }
    val firstNote = remember(session.archives) {
        session.archives.firstOrNull { it.note.isNotBlank() }?.note.orEmpty()
    }

    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = CrateColors.CreamCard,
        onClick = onOpenClick,
        contentPadding = PaddingValues(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // 头部：批次标题、时间与删除按钮。
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = session.label.ifBlank { formatTimestamp(session.createdAtEpochMs) },
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Black),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = buildString {
                            append("${session.archives.size} 个归档")
                            if (session.failedApps.isNotEmpty()) append(" · ${session.failedApps.size} 个失败")
                            append(" · 共 ${formatBytes(session.totalSizeBytes)} · ${formatTimestamp(session.createdAtEpochMs)}")
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onDeleteClick,
                    enabled = !hasLockedArchive
                ) {
                    Icon(
                        imageVector = if (hasLockedArchive) Icons.Rounded.Lock else Icons.Rounded.DeleteOutline,
                        contentDescription = if (hasLockedArchive) "包含已锁定快照，不可删除" else "删除此备份批次",
                        tint = if (hasLockedArchive) MaterialTheme.colorScheme.primary else CrateColors.DangerRed
                    )
                }
            }

            if (firstNote.isNotBlank()) {
                Text(
                    text = "备注：$firstNote",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // 应用图标横向缩略预览条（最多展示 5 个，超出显示 +N）。
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val previewApps = session.archives.take(5)
                previewApps.forEach { rec ->
                    AppIconImage(
                        packageName = rec.packageName,
                        contentDescription = rec.appName,
                        size = 38.dp
                    )
                }
                val overflow = session.archives.size - previewApps.size
                if (overflow > 0) {
                    val shape = RoundedCornerShape(10.dp)
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(shape)
                            .background(CrateColors.KraftPaperDeep)
                            .border(1.5.dp, CrateColors.InkOutline, shape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "+$overflow",
                            style = MaterialTheme.typography.labelMedium.copy(
                                color = CrateColors.InkOutline,
                                fontWeight = FontWeight.ExtraBold
                            )
                        )
                    }
                }
                if (previewApps.isEmpty() && session.failedApps.isNotEmpty()) {
                    Text(
                        text = "${session.failedApps.size} 个应用备份失败",
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Bold
                        )
                    )
                }
            }

            // 批次特性标签行。
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CartoonChip(
                    text = if (session.backupMode == BackupMode.ROOT) "Root 全量" else "无 Root",
                    containerColor = if (session.backupMode == BackupMode.ROOT) {
                        CrateColors.StampGreenLight
                    } else {
                        CrateColors.TapeAmber.copy(alpha = 0.4f)
                    }
                )
                if (hasLockedArchive) {
                    CartoonChip(
                        text = "已锁定防误删",
                        icon = Icons.Rounded.Lock,
                        containerColor = CrateColors.TapeAmber
                    )
                }
                if (session.encryptedCount > 0) {
                    CartoonChip(
                        text = "含加密 (${session.encryptedCount})",
                        icon = Icons.Rounded.Lock,
                        containerColor = CrateColors.AcrylicCyan.copy(alpha = 0.32f)
                    )
                }
                val incrementalCount = session.archives.count { it.isIncremental }
                val totalSkipped = session.archives.sumOf { it.skippedFilesCount }
                if (incrementalCount > 0) {
                    CartoonChip(
                        text = if (totalSkipped > 0) "增量 · 跳过 $totalSkipped 项" else "增量",
                        containerColor = CrateColors.TapeAmber
                    )
                }
                if (verifiedValidCount == session.archives.size && session.archives.isNotEmpty() && session.failedApps.isEmpty()) {
                    CartoonChip(
                        text = "全部文件完好",
                        icon = Icons.Rounded.Verified,
                        containerColor = CrateColors.StampGreenLight,
                        contentColor = CrateColors.StampGreen
                    )
                }
            }

            // 底部行动按钮：完整性校验 + 查看并恢复（默认全选）。
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CartoonButton(
                    text = if (verifyingAny) "校验中..." else "完整性校验",
                    leadingIcon = Icons.Rounded.Verified,
                    enabled = !verifyingAny && session.archives.isNotEmpty(),
                    containerColor = CrateColors.KraftPaperSurface,
                    modifier = Modifier.weight(1f),
                    onClick = onVerifyClick
                )
                CartoonButton(
                    text = "查看并恢复",
                    leadingIcon = Icons.Rounded.Restore,
                    enabled = session.archives.isNotEmpty() || session.failedApps.isNotEmpty(),
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.weight(1f),
                    onClick = onOpenClick
                )
            }
        }
    }
}
