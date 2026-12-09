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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.SelectAll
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
import androidx.compose.ui.unit.sp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.PassphraseDialog
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.viewmodel.CrateBackupUiState

/**
 * 竖版恢复应用选择页（进入时默认全选所选备份批次中的全部应用）。
 *
 * 展示该备份批次内的所有 [ArchiveRecord]，支持：
 * - 快捷「全选」与「清空」按钮，逐项自由增减待恢复应用。
 * - 每行清晰呈现真实图标、版本、归档大小、分身空间（`userLabel`）、系统标识（`系统`）、
 *   保登录态标记（`含完整数据·保登录态`）、加密锁与单项 BLAKE3 校验状态。
 * - 底部常驻汇总条（`已选 X / N 个应用 · 共 XX MB`）与「开始恢复 (X)」主按钮；
 *   若选中项包含 Root 私有数据则弹出简洁说明确认，若含加密归档且无默认口令则弹出 [PassphraseDialog]。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onNavigateBack 返回纸箱仓库批次列表回调。
 * @param onToggleArchive 切换单个归档勾选状态回调。
 * @param onSelectAll 全选当前批次所有归档回调。
 * @param onClearSelection 清空当前批次勾选回调。
 * @param onConfirmStartRestore 确认启动批量恢复并跳转反向拆箱动画舞台回调。
 */
@Composable
fun RestoreSelectionScreen(
    uiState: CrateBackupUiState,
    onNavigateBack: () -> Unit,
    onToggleArchive: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onConfirmStartRestore: (passphraseOverride: String?) -> Unit
) {
    val activeSession = remember(uiState.backupSessions, uiState.activeRestoreSessionId) {
        uiState.backupSessions.firstOrNull { it.sessionId == uiState.activeRestoreSessionId }
    }
    val sessionArchives = activeSession?.archives.orEmpty()
    val selectedArchives = remember(sessionArchives, uiState.selectedRestoreIds) {
        sessionArchives.filter { it.id in uiState.selectedRestoreIds }
    }
    val selectedTotalBytes = remember(selectedArchives) {
        selectedArchives.sumOf { it.archiveSizeBytes }
    }

    var showRootRestoreHint by remember { mutableStateOf(false) }
    var showPassphrasePrompt by remember { mutableStateOf(false) }

    val proceedWithPassphraseCheck = {
        val needsPassphrase = selectedArchives.any { it.encrypted } &&
            uiState.settings.defaultPassphrase.isBlank()
        if (needsPassphrase) {
            showPassphrasePrompt = true
        } else {
            onConfirmStartRestore(null)
        }
    }

    // Root / 私有数据批量恢复前的保登录态说明确认弹窗。
    if (showRootRestoreHint) {
        AlertDialog(
            onDismissRequest = { showRootRestoreHint = false },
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
                    text = "确认批量还原 ${selectedArchives.size} 个应用？",
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Text(
                    text = "将自动还原所选应用本体、应用数据与登录状态及必要权限，尽可能保留原样。",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                CartoonButton(
                    text = "立即开始恢复",
                    containerColor = CrateColors.TapeAmber,
                    onClick = {
                        showRootRestoreHint = false
                        proceedWithPassphraseCheck()
                    }
                )
            },
            dismissButton = {
                CartoonButton(
                    text = "取消",
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = { showRootRestoreHint = false }
                )
            }
        )
    }

    if (showPassphrasePrompt) {
        PassphraseDialog(
            title = "输入密码以批量恢复",
            subtitle = "所选归档包含密码保护文件，请输入备份密码。",
            confirmLabel = "开始恢复",
            onDismiss = { showPassphrasePrompt = false },
            onConfirm = { passphrase ->
                showPassphrasePrompt = false
                onConfirmStartRestore(passphrase)
            }
        )
    }

    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
    ) {
        // 顶部栏：返回 + 批次标题 + 全选/清空操作。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onNavigateBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回仓库",
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = activeSession?.label ?: "选择要恢复的应用",
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Black),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "默认全选本批次所有应用，可按需取消勾选",
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "本批次共 ${sessionArchives.size} 个归档",
                style = MaterialTheme.typography.labelMedium
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CartoonChip(
                    text = "全选",
                    icon = Icons.Rounded.SelectAll,
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = onSelectAll
                )
                CartoonChip(
                    text = "清空",
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = if (selectedArchives.isNotEmpty()) onClearSelection else null
                )
            }
        }

        // 竖版待恢复归档列表。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            if (sessionArchives.isEmpty()) {
                CartoonCard(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    containerColor = CrateColors.KraftPaperSurface
                ) {
                    Text(
                        text = "该备份批次中暂无可恢复的归档记录",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp)
                ) {
                    items(
                        items = sessionArchives,
                        key = { it.id }
                    ) { archive ->
                        RestoreArchiveRowCard(
                            archive = archive,
                            selected = archive.id in uiState.selectedRestoreIds,
                            onToggle = { onToggleArchive(archive.id) }
                        )
                    }
                }
            }
        }

        // 底部常驻汇总与「开始恢复」主行动栏。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(if (isMd3) MaterialTheme.colorScheme.surfaceContainer else CrateColors.KraftPaperSurface)
                .then(if (isMd3) Modifier else Modifier.border(width = 2.dp, color = CrateColors.InkOutline))
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "已选 ${selectedArchives.size} / ${sessionArchives.size} 个应用",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                    )
                    Text(
                        text = "共 ${formatBytes(selectedTotalBytes)}",
                        style = MaterialTheme.typography.labelLarge.copy(
                            color = CrateColors.StampGreen,
                            fontWeight = FontWeight.ExtraBold
                        )
                    )
                }

                CartoonButton(
                    text = if (selectedArchives.isNotEmpty()) {
                        "开始恢复 (${selectedArchives.size})"
                    } else {
                        "请先勾选至少一个归档"
                    },
                    leadingIcon = Icons.Rounded.Restore,
                    enabled = selectedArchives.isNotEmpty(),
                    containerColor = CrateColors.AcrylicMint,
                    contentColor = CrateColors.InkOutline,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val hasRootPrivate = selectedArchives.any {
                            it.backupMode == BackupMode.ROOT || it.includesPrivateData
                        }
                        if (hasRootPrivate) {
                            showRootRestoreHint = true
                        } else {
                            proceedWithPassphraseCheck()
                        }
                    }
                )
            }
        }
    }
}

/**
 * 竖版恢复选择列表中的单行归档卡片。
 *
 * @param archive 归档记录。
 * @param selected 是否已勾选待恢复。
 * @param onToggle 切换勾选状态回调。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RestoreArchiveRowCard(
    archive: ArchiveRecord,
    selected: Boolean,
    onToggle: () -> Unit
) {
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = if (selected) {
            CrateColors.StampGreenLight.copy(alpha = 0.72f)
        } else {
            CrateColors.CreamCard
        },
        cornerRadius = 16.dp,
        shadowOffset = 2.5.dp,
        contentPadding = PaddingValues(11.dp),
        onClick = onToggle
    ) {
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
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = archive.appName,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "v${archive.versionName} · ${archive.packageName}",
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (archive.userId != 0) {
                        RestoreMicroTag(
                            text = archive.userLabel,
                            bg = CrateColors.AcrylicViolet.copy(alpha = 0.28f),
                            fg = CrateColors.InkOutline
                        )
                    }
                    if (archive.isSystemApp) {
                        RestoreMicroTag(
                            text = "系统",
                            bg = CrateColors.KraftPaperDeep,
                            fg = CrateColors.InkSecondary
                        )
                    }
                    if (archive.includesPrivateData && archive.preservesLoginMeta) {
                        RestoreMicroTag(
                            text = "含完整数据·保登录态",
                            bg = CrateColors.StampGreenLight,
                            fg = CrateColors.StampGreen
                        )
                    }
                    if (archive.isIncremental) {
                        RestoreMicroTag(
                            text = if (archive.skippedFilesCount > 0) {
                                "增量 · 跳过 ${archive.skippedFilesCount} 项"
                            } else {
                                "增量"
                            },
                            bg = CrateColors.TapeAmber.copy(alpha = 0.45f),
                            fg = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    if (archive.encrypted) {
                        RestoreMicroTag(
                            text = "已加密",
                            bg = CrateColors.AcrylicCyan.copy(alpha = 0.30f),
                            fg = CrateColors.InkOutline
                        )
                    }
                    when (archive.verifiedState) {
                        VerifyState.VALID -> RestoreMicroTag(
                            text = "文件完好",
                            bg = CrateColors.StampGreenLight,
                            fg = CrateColors.StampGreen
                        )

                        VerifyState.CORRUPTED -> RestoreMicroTag(
                            text = "校验异常",
                            bg = CrateColors.DangerRedLight,
                            fg = CrateColors.DangerRed
                        )

                        VerifyState.VERIFYING -> RestoreMicroTag(
                            text = "校验中",
                            bg = CrateColors.AcrylicCyan.copy(alpha = 0.30f),
                            fg = CrateColors.InkOutline
                        )

                        VerifyState.UNKNOWN -> Unit
                    }
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = formatBytes(archive.archiveSizeBytes),
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = CrateColors.InkOutline,
                        fontWeight = FontWeight.ExtraBold
                    )
                )
                val boxShape = RoundedCornerShape(8.dp)
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(boxShape)
                        .background(if (selected) CrateColors.AcrylicMint else CrateColors.KraftPaperLight)
                        .border(2.dp, CrateColors.InkOutline, boxShape),
                    contentAlignment = Alignment.Center
                ) {
                    if (selected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = "已勾选恢复",
                            tint = CrateColors.InkOutline,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * 恢复选择行内的紧凑卡通微标签。
 */
@Composable
private fun RestoreMicroTag(
    text: String,
    bg: Color,
    fg: Color
) {
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, CrateColors.InkOutline.copy(alpha = 0.55f), shape)
            .padding(horizontal = 5.dp, vertical = 1.5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 9.5.sp,
                lineHeight = 11.sp,
                color = fg,
                fontWeight = FontWeight.ExtraBold
            ),
            maxLines = 1
        )
    }
}
