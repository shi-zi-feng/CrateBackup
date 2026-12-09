package io.cratebackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSession
import io.cratebackup.app.domain.FtpConfig
import io.cratebackup.app.ui.animation.TransferBeamCanvas
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.components.formatSpeed
import io.cratebackup.app.ui.components.formatTimestamp
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.viewmodel.CrateBackupUiState

/**
 * 传输归档两步选择器内部状态枚举。
 */
private enum class TransferPickerStep {
    /** 未打开选择器，显示主传输界面。 */
    CLOSED,

    /** 第 1 步：按日期分组与备份名称选择批次。 */
    PICK_SESSION,

    /** 第 2 步：竖版多选该批次下的全部应用（默认全选）。 */
    PICK_APPS
}

/**
 * 局域网与 FTP 传输中心界面（纯粹双标签：`局域网互传` / `FTP 备份`）。
 *
 * 为局域网发送与 FTP 上传均提供完整的 **两步式按日期与名称选批次 -> 竖版多选应用** 交互，
 * 避免简陋的横向单选条；全部传输 I/O、校验与 MB/s 统计由 Rust `cratebackup-core` 引擎执行。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onNavigateBack 返回上一页回调。
 * @param onStartLanScan 开始局域网 NSD + UDP 广播扫描回调。
 * @param onStopLanScan 停止局域网扫描回调。
 * @param onStartLanReceiver 开启本机局域网接收服务回调。
 * @param onStopLanReceiver 停止本机局域网接收服务回调。
 * @param onSendArchivesToLanPeer 批量发送选中的归档至局域网对端设备回调。
 * @param onUpdateFtpConfig 保存 FTP 服务器配置回调。
 * @param onTestFtpConnection 测试 FTP 连接回调。
 * @param onUploadArchivesToFtp 批量上传选中的归档至 FTP 回调。
 * @param onDownloadFromFtp 从 FTP 下载指定归档回调。
 */
@Composable
fun TransferHubScreen(
    uiState: CrateBackupUiState,
    onNavigateBack: () -> Unit,
    onStartLanScan: () -> Unit,
    onStopLanScan: () -> Unit,
    onStartLanReceiver: () -> Unit,
    onStopLanReceiver: () -> Unit,
    onSendArchivesToLanPeer: (List<ArchiveRecord>, String, Int, String) -> Unit,
    onUpdateFtpConfig: (FtpConfig) -> Unit,
    onTestFtpConnection: () -> Unit,
    onUploadArchivesToFtp: (List<ArchiveRecord>) -> Unit,
    onDownloadFromFtp: (String) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val tabs = listOf("局域网互传", "FTP 备份")

    // 两步式传输归档选择器状态（LAN 与 FTP 共享当前选择，清晰展示已选批次与多选应用）。
    var pickerStep by rememberSaveable { mutableStateOf(TransferPickerStep.CLOSED) }
    var browsingSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var draftSelectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    var confirmedSessionLabel by rememberSaveable { mutableStateOf("") }
    var confirmedSessionDate by rememberSaveable { mutableStateOf("") }
    var confirmedArchiveIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    val confirmedArchives = remember(uiState.archives, confirmedArchiveIds) {
        uiState.archives.filter { it.id in confirmedArchiveIds }
    }

    // 选择器开启时拦截返回键，逐级回退（选应用 -> 选批次 -> 主传输页）。
    if (pickerStep != TransferPickerStep.CLOSED) {
        BackHandler {
            pickerStep = when (pickerStep) {
                TransferPickerStep.PICK_APPS -> TransferPickerStep.PICK_SESSION
                TransferPickerStep.PICK_SESSION -> TransferPickerStep.CLOSED
                TransferPickerStep.CLOSED -> TransferPickerStep.CLOSED
            }
        }

        when (pickerStep) {
            TransferPickerStep.PICK_SESSION -> {
                TransferSessionPickerView(
                    sessions = uiState.backupSessions,
                    onBack = { pickerStep = TransferPickerStep.CLOSED },
                    onPickSession = { session ->
                        browsingSessionId = session.sessionId
                        // 进入某批次时默认全选该批次下所有应用。
                        draftSelectedIds = session.archives.mapTo(LinkedHashSet()) { it.id }
                        pickerStep = TransferPickerStep.PICK_APPS
                    }
                )
            }

            TransferPickerStep.PICK_APPS -> {
                val activeSession = uiState.backupSessions.firstOrNull { it.sessionId == browsingSessionId }
                if (activeSession == null) {
                    pickerStep = TransferPickerStep.PICK_SESSION
                } else {
                    TransferAppPickerView(
                        session = activeSession,
                        selectedIds = draftSelectedIds,
                        onBack = { pickerStep = TransferPickerStep.PICK_SESSION },
                        onToggleArchive = { id ->
                            draftSelectedIds = if (id in draftSelectedIds) {
                                draftSelectedIds - id
                            } else {
                                draftSelectedIds + id
                            }
                        },
                        onSelectAll = {
                            draftSelectedIds = activeSession.archives.mapTo(LinkedHashSet()) { it.id }
                        },
                        onClearAll = { draftSelectedIds = emptySet() },
                        onConfirm = {
                            confirmedSessionLabel = activeSession.label.ifBlank {
                                formatTimestamp(activeSession.createdAtEpochMs)
                            }
                            confirmedSessionDate = formatDateSectionHeader(activeSession.createdAtEpochMs)
                            confirmedArchiveIds = draftSelectedIds
                            pickerStep = TransferPickerStep.CLOSED
                        }
                    )
                }
            }

            TransferPickerStep.CLOSED -> Unit
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // 顶部标题栏。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onNavigateBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回",
                    tint = scheme.onBackground
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "局域网与 FTP 传输",
                    style = MaterialTheme.typography.titleLarge.copy(
                        color = scheme.onBackground,
                        fontWeight = FontWeight.Black
                    )
                )
                Text(
                    text = "局域网发现直连 · FTP 远程备份",
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant
                )
            }
        }

        // 双段式顶部分段选择器（局域网互传 / FTP 备份）。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            tabs.forEachIndexed { index, label ->
                val active = selectedTab == index
                CartoonButton(
                    text = label,
                    containerColor = if (active) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                    modifier = Modifier.weight(1f),
                    shadowOffset = 2.dp,
                    onClick = { selectedTab = index }
                )
            }
        }

        // 分段内容区。
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (selectedTab == 0) {
                LanTransferTabContent(
                    uiState = uiState,
                    confirmedSessionDate = confirmedSessionDate,
                    confirmedSessionLabel = confirmedSessionLabel,
                    confirmedArchives = confirmedArchives,
                    onOpenPicker = { pickerStep = TransferPickerStep.PICK_SESSION },
                    onStartLanScan = onStartLanScan,
                    onStopLanScan = onStopLanScan,
                    onStartLanReceiver = onStartLanReceiver,
                    onStopLanReceiver = onStopLanReceiver,
                    onSendArchivesToLanPeer = onSendArchivesToLanPeer
                )
            } else {
                FtpBackupTabContent(
                    uiState = uiState,
                    confirmedSessionDate = confirmedSessionDate,
                    confirmedSessionLabel = confirmedSessionLabel,
                    confirmedArchives = confirmedArchives,
                    onOpenPicker = { pickerStep = TransferPickerStep.PICK_SESSION },
                    onUpdateFtpConfig = onUpdateFtpConfig,
                    onTestFtpConnection = onTestFtpConnection,
                    onUploadArchivesToFtp = onUploadArchivesToFtp,
                    onDownloadFromFtp = onDownloadFromFtp
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
        }
    }
}

/**
 * 传输归档第 1 步：按日期分组与备份名称选择历史批次。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TransferSessionPickerView(
    sessions: List<BackupSession>,
    onBack: () -> Unit,
    onPickSession: (BackupSession) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val sessionsByDate = remember(sessions) {
        sessions.groupBy { formatDateSectionHeader(it.createdAtEpochMs) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回传输页",
                    tint = scheme.onBackground
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "第 1 步 · 选择备份批次",
                    style = MaterialTheme.typography.titleLarge.copy(
                        color = scheme.onBackground,
                        fontWeight = FontWeight.Black
                    )
                )
                Text(
                    text = "按日期与备份名称浏览，点击批次进入竖版应用多选",
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant
                )
            }
        }

        if (sessions.isEmpty()) {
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
                            tint = scheme.primary,
                            modifier = Modifier.size(44.dp)
                        )
                        Text("暂无可传输的备份批次", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "请先在首页完成至少一次打包备份后再来选择传输。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                sessionsByDate.forEach { (dateHeader, daySessions) ->
                    item(key = "transfer_date_$dateHeader") {
                        Text(
                            text = dateHeader,
                            style = MaterialTheme.typography.titleMedium.copy(
                                color = scheme.primary,
                                fontWeight = FontWeight.ExtraBold
                            ),
                            modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
                        )
                    }
                    items(items = daySessions, key = { it.sessionId }) { session ->
                        CartoonCard(
                            modifier = Modifier.fillMaxWidth(),
                            containerColor = CrateColors.CreamCard,
                            onClick = { onPickSession(session) },
                            contentPadding = PaddingValues(14.dp)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                            text = "${session.archives.size} 个应用 · 共 ${formatBytes(session.totalSizeBytes)} · ${formatTimestamp(session.createdAtEpochMs)}",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = scheme.onSurfaceVariant
                                        )
                                    }
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                                        contentDescription = "进入选择应用",
                                        tint = scheme.onSurfaceVariant
                                    )
                                }

                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    CartoonChip(
                                        text = if (session.backupMode == BackupMode.ROOT) "Root 全量" else "无 Root",
                                        containerColor = if (session.backupMode == BackupMode.ROOT) {
                                            CrateColors.StampGreenLight
                                        } else {
                                            CrateColors.KraftPaperSurface
                                        }
                                    )
                                    if (session.encryptedCount > 0) {
                                        CartoonChip(
                                            text = "含加密 (${session.encryptedCount})",
                                            icon = Icons.Rounded.Lock,
                                            containerColor = CrateColors.AcrylicCyan.copy(alpha = 0.30f)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 传输归档第 2 步：竖版多选该批次下的待传输应用（默认全选，底部实时汇总与确认）。
 */
@Composable
private fun TransferAppPickerView(
    session: BackupSession,
    selectedIds: Set<String>,
    onBack: () -> Unit,
    onToggleArchive: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearAll: () -> Unit,
    onConfirm: () -> Unit
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current

    val selectedCount = session.archives.count { it.id in selectedIds }
    val selectedBytes = session.archives
        .asSequence()
        .filter { it.id in selectedIds }
        .sumOf { it.archiveSizeBytes }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background)
            .statusBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回批次选择",
                    tint = scheme.onBackground
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "第 2 步 · 勾选要传输的应用",
                    style = MaterialTheme.typography.titleLarge.copy(
                        color = scheme.onBackground,
                        fontWeight = FontWeight.Black
                    )
                )
                Text(
                    text = session.label.ifBlank { formatTimestamp(session.createdAtEpochMs) },
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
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
                text = "本批次共 ${session.archives.size} 个应用（默认全选）",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant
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
                    onClick = if (selectedCount > 0) onClearAll else null
                )
            }
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(items = session.archives, key = { it.id }) { archive ->
                val checked = archive.id in selectedIds
                val shape = RoundedCornerShape(if (isMd3) 16.dp else 14.dp)
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .clickable { onToggleArchive(archive.id) },
                    shape = shape,
                    color = if (checked) scheme.primaryContainer.copy(alpha = 0.45f) else scheme.surfaceContainerLow,
                    border = if (isMd3) {
                        if (checked) BorderStroke(1.2.dp, scheme.primary.copy(alpha = 0.6f)) else null
                    } else {
                        BorderStroke(1.5.dp, semantics.borderColor)
                    }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 11.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AppIconImage(
                            packageName = archive.packageName,
                            contentDescription = archive.appName,
                            size = 44.dp
                        )
                        Spacer(modifier = Modifier.width(11.dp))
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text(
                                text = archive.appName,
                                style = MaterialTheme.typography.titleMedium.copy(
                                    color = scheme.onSurface,
                                    fontWeight = FontWeight.ExtraBold
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "v${archive.versionName} · ${archive.packageName}",
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                if (archive.userId != 0) {
                                    TransferTinyBadge(archive.userLabel, semantics.violetContainer, semantics.onVioletContainer)
                                }
                                if (archive.isSystemApp) {
                                    TransferTinyBadge("系统", scheme.surfaceContainerHigh, scheme.onSurfaceVariant)
                                }
                                if (archive.isIncremental) {
                                    TransferTinyBadge("增量", semantics.accentContainer, semantics.onAccentContainer)
                                }
                                if (archive.includesPrivateData) {
                                    TransferTinyBadge("含数据", semantics.successContainer, semantics.onSuccessContainer)
                                }
                            }
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = formatBytes(archive.archiveSizeBytes),
                                style = MaterialTheme.typography.labelMedium.copy(
                                    color = scheme.onSurface,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            )
                            val boxShape = RoundedCornerShape(8.dp)
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .clip(boxShape)
                                    .background(if (checked) semantics.accentContainer else scheme.background)
                                    .border(1.5.dp, if (checked) scheme.primary else semantics.borderColor, boxShape),
                                contentAlignment = Alignment.Center
                            ) {
                                if (checked) {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = "已勾选",
                                        tint = semantics.onAccentContainer,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 底部常驻汇总与确认选择按钮。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(scheme.surfaceContainer)
                .then(if (isMd3) Modifier else Modifier.border(1.5.dp, semantics.borderColor))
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
                        text = "已选 $selectedCount / ${session.archives.size} 个应用",
                        style = MaterialTheme.typography.titleMedium.copy(
                            color = scheme.onSurface,
                            fontWeight = FontWeight.ExtraBold
                        )
                    )
                    Text(
                        text = "共 ${formatBytes(selectedBytes)}",
                        style = MaterialTheme.typography.labelLarge.copy(
                            color = scheme.primary,
                            fontWeight = FontWeight.ExtraBold
                        )
                    )
                }
                CartoonButton(
                    text = if (selectedCount > 0) "确认选择 ($selectedCount)" else "请至少勾选一个应用",
                    leadingIcon = Icons.Rounded.Check,
                    enabled = selectedCount > 0,
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onConfirm
                )
            }
        }
    }
}

/**
 * 已选待传输归档汇总卡（供 LAN 与 FTP 共用，点击进入两步按日期与名称选择器）。
 */
@Composable
private fun SelectedTransferArchivesCard(
    sessionDate: String,
    sessionLabel: String,
    selectedArchives: List<ArchiveRecord>,
    onOpenPicker: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val totalBytes = remember(selectedArchives) { selectedArchives.sumOf { it.archiveSizeBytes } }

    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = CrateColors.KraftPaperSurface,
        onClick = onOpenPicker,
        contentPadding = PaddingValues(12.dp)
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
                Icon(
                    imageVector = Icons.Rounded.FolderOpen,
                    contentDescription = null,
                    tint = scheme.primary
                )
                Column {
                    Text(
                        text = if (selectedArchives.isNotEmpty()) {
                            "已选 ${selectedArchives.size} 个应用 · 共 ${formatBytes(totalBytes)}"
                        } else {
                            "选择要传输的备份归档"
                        },
                        style = MaterialTheme.typography.titleMedium.copy(
                            color = scheme.onSurface,
                            fontWeight = FontWeight.ExtraBold
                        )
                    )
                    Text(
                        text = if (selectedArchives.isNotEmpty()) {
                            "$sessionDate · $sessionLabel"
                        } else {
                            "按日期与备份名称选批次 → 竖版多选应用"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            CartoonChip(
                text = if (selectedArchives.isNotEmpty()) "重新选择" else "去选择",
                containerColor = CrateColors.TapeAmber,
                onClick = onOpenPicker
            )
        }
    }
}

/**
 * Tab 1：局域网自动发现与批量高速 P2P 互传内容区。
 */
@Composable
private fun LanTransferTabContent(
    uiState: CrateBackupUiState,
    confirmedSessionDate: String,
    confirmedSessionLabel: String,
    confirmedArchives: List<ArchiveRecord>,
    onOpenPicker: () -> Unit,
    onStartLanScan: () -> Unit,
    onStopLanScan: () -> Unit,
    onStartLanReceiver: () -> Unit,
    onStopLanReceiver: () -> Unit,
    onSendArchivesToLanPeer: (List<ArchiveRecord>, String, Int, String) -> Unit
) {
    val lan = uiState.lanState
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current

    var targetHost by rememberSaveable { mutableStateOf("") }
    var targetPort by rememberSaveable { mutableStateOf("45872") }
    var targetPairingCode by rememberSaveable { mutableStateOf("") }

    // 0. 实时局域网雷达搜索与高速数据包飞渡动效画布。
    TransferBeamCanvas(
        isScanning = lan.isScanning,
        isTransferring = lan.isSending || (lan.isReceiving && lan.bytesTransferred > 0L),
        isReceiving = lan.isReceiving && !lan.isSending,
        isFtpMode = false,
        speedBytesPerSec = lan.speedBytesPerSec,
        modifier = Modifier
            .fillMaxWidth()
            .height(104.dp)
    )

    // 1. 本机接收服务卡片。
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
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(Icons.Rounded.Wifi, contentDescription = null, tint = scheme.primary)
                    Text(
                        text = "本机局域网接收",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                    )
                }
                CartoonChip(
                    text = if (lan.isReceiving) "监听中" else "未开启",
                    containerColor = if (lan.isReceiving) CrateColors.StampGreenLight else CrateColors.KraftPaperSurface
                )
            }

            if (lan.isReceiving) {
                Column {
                    Text(
                        text = "本机地址：${lan.localIp.ifBlank { "获取中..." }}:${lan.listenPort}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant
                    )
                    Text(
                        text = "配对码：${lan.pairingCode.ifBlank { "------" }}",
                        style = MaterialTheme.typography.headlineMedium.copy(
                            color = scheme.primary,
                            fontWeight = FontWeight.Black
                        )
                    )
                }
            }

            if (!lan.lastReceivedPath.isNullOrBlank()) {
                Text(
                    text = "最近接收：${lan.lastReceivedPath}",
                    style = MaterialTheme.typography.labelMedium,
                    color = semantics.onSuccessContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            CartoonButton(
                text = if (lan.isReceiving) "停止本机接收" else "开启本机接收（自动广播）",
                leadingIcon = if (lan.isReceiving) Icons.Rounded.Stop else Icons.Rounded.Wifi,
                containerColor = if (lan.isReceiving) CrateColors.DangerRed else CrateColors.TapeAmber,
                modifier = Modifier.fillMaxWidth(),
                onClick = if (lan.isReceiving) onStopLanReceiver else onStartLanReceiver
            )
        }
    }

    // 2. 局域网设备自动发现卡片。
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
                    text = "局域网设备发现 (${lan.discoveredPeers.size})",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                )
                CartoonChip(
                    text = if (lan.isScanning) "停止扫描" else "扫描设备",
                    icon = if (lan.isScanning) Icons.Rounded.Stop else Icons.Rounded.Radar,
                    containerColor = if (lan.isScanning) CrateColors.DangerRedLight else CrateColors.TapeAmber,
                    onClick = if (lan.isScanning) onStopLanScan else onStartLanScan
                )
            }

            if (lan.discoveredPeers.isEmpty()) {
                Text(
                    text = if (lan.isScanning) {
                        "正在自动搜索附近已开启接收的局域网设备..."
                    } else {
                        "点击「扫描设备」自动发现同局域网内已开启接收的设备，或直接输入 IP。"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant
                )
            } else {
                lan.discoveredPeers.forEach { peer ->
                    val shape = RoundedCornerShape(12.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(scheme.surfaceContainer)
                            .border(1.dp, semantics.borderColor, shape)
                            .clickable {
                                targetHost = peer.host
                                targetPort = peer.port.toString()
                            }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = peer.deviceName,
                                style = MaterialTheme.typography.titleMedium,
                                color = scheme.onSurface
                            )
                            Text(
                                text = "${peer.host}:${peer.port}",
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant
                            )
                        }
                        CartoonChip(text = "局域网发现", containerColor = CrateColors.StampGreenLight)
                    }
                }
            }
        }
    }

    // 3. 批量发送选中归档卡片（含完整两步选择器入口）。
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = CrateColors.CreamCard,
        contentPadding = PaddingValues(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "批量发送至局域网设备",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
            )

            SelectedTransferArchivesCard(
                sessionDate = confirmedSessionDate,
                sessionLabel = confirmedSessionLabel,
                selectedArchives = confirmedArchives,
                onOpenPicker = onOpenPicker
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = targetHost,
                    onValueChange = { targetHost = it },
                    label = { Text("对端 IP") },
                    singleLine = true,
                    modifier = Modifier.weight(1.4f),
                    shape = RoundedCornerShape(12.dp)
                )
                OutlinedTextField(
                    value = targetPort,
                    onValueChange = { targetPort = it.filter(Char::isDigit) },
                    label = { Text("端口") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(0.8f),
                    shape = RoundedCornerShape(12.dp)
                )
            }

            OutlinedTextField(
                value = targetPairingCode,
                onValueChange = { targetPairingCode = it },
                label = { Text("6 位配对码") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )

            if (lan.isSending || lan.isReceiving || lan.statusMessage.isNotBlank()) {
                TransferProgressBox(
                    progressFraction = lan.progressFraction,
                    bytesTransferred = lan.bytesTransferred,
                    totalBytes = lan.totalBytes,
                    speedBytesPerSec = lan.speedBytesPerSec,
                    statusMessage = lan.statusMessage
                )
            }

            CartoonButton(
                text = if (lan.isSending) {
                    "高速发送中..."
                } else if (confirmedArchives.isNotEmpty()) {
                    "开始局域网发送 (${confirmedArchives.size})"
                } else {
                    "请先选择要传输的备份归档"
                },
                leadingIcon = Icons.AutoMirrored.Rounded.Send,
                enabled = !lan.isSending && confirmedArchives.isNotEmpty() && targetHost.isNotBlank() && targetPairingCode.isNotBlank(),
                containerColor = CrateColors.TapeAmber,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val portInt = targetPort.toIntOrNull() ?: 45872
                    onSendArchivesToLanPeer(confirmedArchives, targetHost.trim(), portInt, targetPairingCode.trim())
                }
            )
        }
    }
}

/**
 * Tab 2：纯 Rust 被动模式 FTP 批量上传与下载内容区。
 */
@Composable
private fun FtpBackupTabContent(
    uiState: CrateBackupUiState,
    confirmedSessionDate: String,
    confirmedSessionLabel: String,
    confirmedArchives: List<ArchiveRecord>,
    onOpenPicker: () -> Unit,
    onUpdateFtpConfig: (FtpConfig) -> Unit,
    onTestFtpConnection: () -> Unit,
    onUploadArchivesToFtp: (List<ArchiveRecord>) -> Unit,
    onDownloadFromFtp: (String) -> Unit
) {
    val cfg = uiState.settings.ftpConfig
    val ftp = uiState.ftpState
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current

    var host by remember(cfg.host) { mutableStateOf(cfg.host) }
    var port by remember(cfg.port) { mutableStateOf(cfg.port.toString()) }
    var username by remember(cfg.username) { mutableStateOf(cfg.username) }
    var password by remember(cfg.password) { mutableStateOf(cfg.password) }
    var remoteDir by remember(cfg.remoteDir) { mutableStateOf(cfg.remoteDir) }
    var autoUpload by remember(cfg.autoUploadAfterBackup) { mutableStateOf(cfg.autoUploadAfterBackup) }
    var pwdVisible by remember { mutableStateOf(false) }
    var remoteDownloadName by rememberSaveable { mutableStateOf("") }

    // 0. 实时 FTP 高速数据包飞渡动效画布。
    TransferBeamCanvas(
        isScanning = false,
        isTransferring = ftp.isTransferring,
        isReceiving = false,
        isFtpMode = true,
        speedBytesPerSec = ftp.speedBytesPerSec,
        modifier = Modifier
            .fillMaxWidth()
            .height(104.dp)
    )

    // 1. FTP 服务器配置卡片。
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = CrateColors.CreamCard,
        contentPadding = PaddingValues(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "FTP 远程服务器配置",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("服务器地址") },
                    singleLine = true,
                    modifier = Modifier.weight(1.4f),
                    shape = RoundedCornerShape(12.dp)
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter(Char::isDigit) },
                    label = { Text("端口") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(0.7f),
                    shape = RoundedCornerShape(12.dp)
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("用户名") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("密码") },
                    singleLine = true,
                    visualTransformation = if (pwdVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { pwdVisible = !pwdVisible }) {
                            Icon(
                                imageVector = if (pwdVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (pwdVisible) "隐藏密码" else "显示密码"
                            )
                        }
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                )
            }

            OutlinedTextField(
                value = remoteDir,
                onValueChange = { remoteDir = it },
                label = { Text("远程存放目录") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "备份后自动上传至 FTP", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "本地打包完成后立即流式同步到 FTP 目录",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = autoUpload,
                    onCheckedChange = { checked ->
                        autoUpload = checked
                        onUpdateFtpConfig(
                            FtpConfig(
                                host = host.trim(),
                                port = port.toIntOrNull() ?: 21,
                                username = username.trim(),
                                password = password,
                                remoteDir = remoteDir.trim().ifBlank { "/CrateBackup" },
                                autoUploadAfterBackup = checked
                            )
                        )
                    }
                )
            }

            if (ftp.lastTestMessage.isNotBlank()) {
                Text(
                    text = ftp.lastTestMessage,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (ftp.lastTestSuccess == true) semantics.onSuccessContainer else scheme.error
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CartoonButton(
                    text = "保存配置",
                    leadingIcon = Icons.Rounded.Save,
                    containerColor = CrateColors.KraftPaperSurface,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onUpdateFtpConfig(
                            FtpConfig(
                                host = host.trim(),
                                port = port.toIntOrNull() ?: 21,
                                username = username.trim(),
                                password = password,
                                remoteDir = remoteDir.trim().ifBlank { "/CrateBackup" },
                                autoUploadAfterBackup = autoUpload
                            )
                        )
                    }
                )
                CartoonButton(
                    text = if (ftp.isTesting) "测试中..." else "测试连接",
                    leadingIcon = Icons.Rounded.Verified,
                    enabled = !ftp.isTesting && host.isNotBlank(),
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onUpdateFtpConfig(
                            FtpConfig(
                                host = host.trim(),
                                port = port.toIntOrNull() ?: 21,
                                username = username.trim(),
                                password = password,
                                remoteDir = remoteDir.trim().ifBlank { "/CrateBackup" },
                                autoUploadAfterBackup = autoUpload
                            )
                        )
                        onTestFtpConnection()
                    }
                )
            }
        }
    }

    // 2. 批量上传至 FTP / 下载远程归档卡片。
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = CrateColors.CreamCard,
        contentPadding = PaddingValues(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "批量上传 / 下载归档",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
            )

            SelectedTransferArchivesCard(
                sessionDate = confirmedSessionDate,
                sessionLabel = confirmedSessionLabel,
                selectedArchives = confirmedArchives,
                onOpenPicker = onOpenPicker
            )

            CartoonButton(
                text = if (ftp.isTransferring) {
                    "传输中..."
                } else if (confirmedArchives.isNotEmpty()) {
                    "上传至 FTP (${confirmedArchives.size})"
                } else {
                    "请先选择要传输的备份归档"
                },
                leadingIcon = Icons.Rounded.CloudUpload,
                enabled = !ftp.isTransferring && confirmedArchives.isNotEmpty() && host.isNotBlank(),
                containerColor = CrateColors.TapeAmber,
                modifier = Modifier.fillMaxWidth(),
                onClick = { onUploadArchivesToFtp(confirmedArchives) }
            )

            OutlinedTextField(
                value = remoteDownloadName,
                onValueChange = { remoteDownloadName = it },
                label = { Text("远程归档文件名（如 com.example_xxx.cbak）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )

            CartoonButton(
                text = "从 FTP 下载归档",
                leadingIcon = Icons.Rounded.CloudDownload,
                enabled = !ftp.isTransferring && remoteDownloadName.isNotBlank() && host.isNotBlank(),
                containerColor = CrateColors.KraftPaperSurface,
                modifier = Modifier.fillMaxWidth(),
                onClick = { onDownloadFromFtp(remoteDownloadName.trim()) }
            )

            if (ftp.isTransferring || ftp.statusMessage.isNotBlank()) {
                TransferProgressBox(
                    progressFraction = ftp.progressFraction,
                    bytesTransferred = ftp.bytesTransferred,
                    totalBytes = ftp.totalBytes,
                    speedBytesPerSec = ftp.speedBytesPerSec,
                    statusMessage = ftp.statusMessage
                )
            }
        }
    }
}

/**
 * 传输多选行内的小徽章胶囊。
 */
@Composable
private fun TransferTinyBadge(text: String, bg: Color, fg: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .padding(horizontal = 5.dp, vertical = 1.5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 9.5.sp,
                lineHeight = 11.sp,
                color = fg,
                fontWeight = FontWeight.Bold
            ),
            maxLines = 1
        )
    }
}

/**
 * 通用实时传输速率与进度条展示块（LAN / FTP 复用）。
 */
@Composable
private fun TransferProgressBox(
    progressFraction: Float,
    bytesTransferred: Long,
    totalBytes: Long,
    speedBytesPerSec: Long,
    statusMessage: String
) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = formatSpeed(speedBytesPerSec),
                style = MaterialTheme.typography.labelLarge,
                color = scheme.primary
            )
            Text(
                text = "${formatBytes(bytesTransferred)} / ${formatBytes(totalBytes)}",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant
            )
        }
        LinearProgressIndicator(
            progress = { progressFraction.coerceIn(0f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
        )
        if (statusMessage.isNotBlank()) {
            Text(
                text = statusMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant
            )
        }
    }
}
