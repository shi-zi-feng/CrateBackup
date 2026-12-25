package io.cratebackup.app.ui.screens

import android.Manifest
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.data.WebDavEndpoint
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSession
import io.cratebackup.app.domain.CloudProtocol
import io.cratebackup.app.domain.CloudRemoteConfig
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.FtpConfig
import io.cratebackup.app.domain.LanPeer
import io.cratebackup.app.service.RuntimePermissionHelper
import io.cratebackup.app.transfer.QrCodeHelper
import io.cratebackup.app.ui.animation.TransferBeamCanvas
import io.cratebackup.app.ui.animation.formatSteadySpeed
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.QrCameraScannerDialog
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
 * @param onCancelLanSend 取消当前正在进行的局域网批量发送任务回调。
 * @param onLocalNetworkPermissionDenied 用户拒绝 Android 17+ 本地网络权限时的提示回调。
 * @param onGenerateLanQr 生成本机局域网配对二维码位图回调。
 * @param onHandleScannedQr 处理扫码/选图解析出的配对 URI 文本回调。
 * @param onUpdateFtpConfig 保存 FTP 服务器配置回调。
 * @param onTestFtpConnection 测试 FTP 连接回调。
 * @param onUploadArchivesToFtp 批量上传选中的归档至 FTP 回调。
 * @param onDownloadFromFtp 从 FTP 下载指定归档回调。
 * @param onUpdateCloudConfig 保存 WebDAV/SFTP/SMB 云端配置回调。
 * @param onTestCloudConnection 测试云端/NAS 连通性回调。
 * @param onUploadArchivesToCloud 批量上传选中归档至云端/NAS 回调。
 * @param onDownloadFromCloud 从云端/NAS 下载指定归档回调。
 */
@Composable
fun TransferHubScreen(
    uiState: CrateBackupUiState,
    onNavigateBack: () -> Unit,
    onStartLanScan: () -> Unit,
    onStopLanScan: () -> Unit,
    onStartLanReceiver: () -> Unit,
    onStopLanReceiver: () -> Unit,
    onPinLanPeer: (LanPeer) -> Unit = {},
    onUnpinLanPeer: () -> Unit = {},
    onProbeLanPeer: (LanPeer) -> Unit = {},
    onUpdateLanTargetHost: (String) -> Unit = {},
    onUpdateLanTargetPort: (Int) -> Unit = {},
    onUpdateLanTargetPairingCode: (String) -> Unit = {},
    onClearLanTargetPairingCode: () -> Unit = {},
    onRegenerateLanPairingCode: () -> Unit = {},
    onUpdateAllowDirectLan: (Boolean) -> Unit = {},
    onUpdateWifiDirectEnabled: (Boolean) -> Unit = {},
    onCreateWifiDirectGroup: () -> Unit = {},
    onDiscoverWifiDirectPeers: () -> Unit = {},
    onConnectWifiDirectPeer: (String, String) -> Unit = { _, _ -> },
    onSendArchivesToLanPeer: (List<ArchiveRecord>, String, Int, String) -> Unit,
    onCancelLanSend: () -> Unit = {},
    onLocalNetworkPermissionDenied: () -> Unit = {},
    onGenerateLanQr: () -> Bitmap?,
    onHandleScannedQr: (String) -> Unit,
    onUpdateFtpConfig: (FtpConfig) -> Unit,
    onTestFtpConnection: () -> Unit,
    onUploadArchivesToFtp: (List<ArchiveRecord>) -> Unit,
    onDownloadFromFtp: (String) -> Unit,
    onUpdateCloudConfig: (CloudRemoteConfig) -> Unit,
    onTestCloudConnection: () -> Unit,
    onUploadArchivesToCloud: (List<ArchiveRecord>) -> Unit,
    onDownloadFromCloud: (String) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val tabs = listOf("局域网一键换机", "云端 / NAS")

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
                    text = "局域网与云端传输",
                    style = MaterialTheme.typography.titleLarge.copy(
                        color = scheme.onBackground,
                        fontWeight = FontWeight.Black
                    )
                )
                Text(
                    text = "扫码一键换机 · WebDAV / SFTP / SMB / FTP 断点续传",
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
                    onPinLanPeer = onPinLanPeer,
                    onUnpinLanPeer = onUnpinLanPeer,
                    onProbeLanPeer = onProbeLanPeer,
                    onUpdateLanTargetHost = onUpdateLanTargetHost,
                    onUpdateLanTargetPort = onUpdateLanTargetPort,
                    onUpdateLanTargetPairingCode = onUpdateLanTargetPairingCode,
                    onClearLanTargetPairingCode = onClearLanTargetPairingCode,
                    onRegenerateLanPairingCode = onRegenerateLanPairingCode,
                    onUpdateAllowDirectLan = onUpdateAllowDirectLan,
                    onUpdateWifiDirectEnabled = onUpdateWifiDirectEnabled,
                    onCreateWifiDirectGroup = onCreateWifiDirectGroup,
                    onDiscoverWifiDirectPeers = onDiscoverWifiDirectPeers,
                    onConnectWifiDirectPeer = onConnectWifiDirectPeer,
                    onSendArchivesToLanPeer = onSendArchivesToLanPeer,
                    onCancelLanSend = onCancelLanSend,
                    onLocalNetworkPermissionDenied = onLocalNetworkPermissionDenied,
                    onGenerateLanQr = onGenerateLanQr,
                    onHandleScannedQr = onHandleScannedQr
                )
            } else {
                RemoteCloudAndFtpTabContent(
                    uiState = uiState,
                    confirmedSessionDate = confirmedSessionDate,
                    confirmedSessionLabel = confirmedSessionLabel,
                    confirmedArchives = confirmedArchives,
                    onOpenPicker = { pickerStep = TransferPickerStep.PICK_SESSION },
                    onUpdateFtpConfig = onUpdateFtpConfig,
                    onTestFtpConnection = onTestFtpConnection,
                    onUploadArchivesToFtp = onUploadArchivesToFtp,
                    onDownloadFromFtp = onDownloadFromFtp,
                    onUpdateCloudConfig = onUpdateCloudConfig,
                    onTestCloudConnection = onTestCloudConnection,
                    onUploadArchivesToCloud = onUploadArchivesToCloud,
                    onDownloadFromCloud = onDownloadFromCloud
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
                        if (archive.isExtendedData) {
                            val extIcon = when (archive.extendedDataType) {
                                ExtendedDataType.CONTACTS -> Icons.Rounded.Contacts
                                ExtendedDataType.SMS -> Icons.Rounded.Sms
                                ExtendedDataType.CALL_LOGS -> Icons.Rounded.Call
                                ExtendedDataType.WIFI_CONFIG -> Icons.Rounded.Wifi
                                ExtendedDataType.LAUNCHER_LAYOUT -> Icons.Rounded.Dashboard
                                ExtendedDataType.NOTES -> Icons.Rounded.EditNote
                                ExtendedDataType.RECORDINGS -> Icons.Rounded.Mic
                                ExtendedDataType.FILES -> Icons.Rounded.Folder
                                ExtendedDataType.PHOTOS -> Icons.Rounded.PhotoLibrary
                                ExtendedDataType.VIDEOS -> Icons.Rounded.PhotoLibrary
                                ExtendedDataType.PHOTOS_VIDEOS -> Icons.Rounded.PhotoLibrary
                                null -> Icons.Rounded.FolderOpen
                            }
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(scheme.tertiaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = extIcon,
                                    contentDescription = archive.appName,
                                    tint = scheme.onTertiaryContainer,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        } else {
                            AppIconImage(
                                packageName = archive.packageName,
                                contentDescription = archive.appName,
                                size = 44.dp
                            )
                        }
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
                                if (archive.isExtendedData) {
                                    TransferTinyBadge("扩展数据", semantics.cyanContainer, semantics.onCyanContainer)
                                }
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
 * Tab 1：局域网自动发现、二维码一键配对与批量高速直连互传内容区。
 */
@OptIn(ExperimentalLayoutApi::class)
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
    onPinLanPeer: (LanPeer) -> Unit,
    onUnpinLanPeer: () -> Unit,
    onProbeLanPeer: (LanPeer) -> Unit,
    onUpdateLanTargetHost: (String) -> Unit,
    onUpdateLanTargetPort: (Int) -> Unit,
    onUpdateLanTargetPairingCode: (String) -> Unit,
    onClearLanTargetPairingCode: () -> Unit,
    onRegenerateLanPairingCode: () -> Unit,
    onUpdateAllowDirectLan: (Boolean) -> Unit,
    onUpdateWifiDirectEnabled: (Boolean) -> Unit,
    onCreateWifiDirectGroup: () -> Unit,
    onDiscoverWifiDirectPeers: () -> Unit,
    onConnectWifiDirectPeer: (String, String) -> Unit,
    onSendArchivesToLanPeer: (List<ArchiveRecord>, String, Int, String) -> Unit,
    onCancelLanSend: () -> Unit,
    onLocalNetworkPermissionDenied: () -> Unit,
    onGenerateLanQr: () -> Bitmap?,
    onHandleScannedQr: (String) -> Unit
) {
    val context = LocalContext.current
    val lan = uiState.lanState
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current

    var localNetworkGranted by remember {
        mutableStateOf(RuntimePermissionHelper.isLocalNetworkPermissionGranted(context))
    }

    /**
     * 执行局域网操作前统一检查 Android 17+ `ACCESS_LOCAL_NETWORK` 权限；
     * 若未授权则拉起系统弹窗，授权通过后自动续行 [action]。
     *
     * @param action 获得权限后需要执行的局域网操作。
     */
    val runWithLocalNetworkPermission: (() -> Unit) -> Unit = { action ->
        val activity = RuntimePermissionHelper.findMainActivity(context)
        if (RuntimePermissionHelper.isLocalNetworkPermissionGranted(context)) {
            localNetworkGranted = true
            action()
        } else if (activity != null) {
            activity.ensureLocalNetworkPermission { granted ->
                localNetworkGranted = granted
                if (granted) {
                    action()
                } else {
                    onLocalNetworkPermissionDenied()
                }
            }
        } else {
            onLocalNetworkPermissionDenied()
        }
    }

    // 进入局域网互传页时自动申请 Android 17+ 本地网络权限，并在授权后自动开启设备扫描与固定设备探测。
    LaunchedEffect(Unit) {
        if (!localNetworkGranted) {
            val activity = RuntimePermissionHelper.findMainActivity(context)
            activity?.ensureLocalNetworkPermission { granted ->
                localNetworkGranted = granted
                if (granted) {
                    if (!lan.isScanning) onStartLanScan()
                    lan.pinnedPeer?.let(onProbeLanPeer)
                } else {
                    onLocalNetworkPermissionDenied()
                }
            }
        } else {
            if (!lan.isScanning) onStartLanScan()
            lan.pinnedPeer?.let(onProbeLanPeer)
        }
    }

    val targetHost = lan.targetHost
    var targetPortText by remember(lan.targetPort) { mutableStateOf(lan.targetPort.toString()) }
    val targetPairingCode = lan.targetPairingCode
    var showQrSourceDialog by remember { mutableStateOf(false) }
    var showCameraScanner by remember { mutableStateOf(false) }

    val applyDecodedQr = { decoded: String ->
        onHandleScannedQr(decoded)
        QrCodeHelper.decodePairingUri(decoded)?.let { payload ->
            onUpdateLanTargetHost(payload.host)
            onUpdateLanTargetPort(payload.port)
            targetPortText = payload.port.toString()
            onUpdateLanTargetPairingCode(payload.code)
        }
    }

    val cameraPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showCameraScanner = true
        }
    }

    // 从相册选择配对二维码图片并自动填充对端 IP / 端口 / 配对码。
    val qrImagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val bmp = BitmapFactory.decodeStream(stream)
                    val decoded = bmp?.let { QrCodeHelper.decodeQrFromBitmap(it) }
                    if (!decoded.isNullOrBlank()) {
                        applyDecodedQr(decoded)
                    }
                }
            }
        }
    }

    if (showCameraScanner) {
        QrCameraScannerDialog(
            onDismiss = { showCameraScanner = false },
            onQrDecoded = { text ->
                showCameraScanner = false
                applyDecodedQr(text)
            }
        )
    }

    if (showQrSourceDialog) {
        AlertDialog(
            onDismissRequest = { showQrSourceDialog = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(22.dp),
            title = { Text("扫描二维码", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "请选择扫码方式，识别后将自动填充对端地址与 6 位配对码。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant
                    )
                    CartoonButton(
                        text = "相机实时扫码",
                        leadingIcon = Icons.Rounded.CameraAlt,
                        containerColor = CrateColors.TapeAmber,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            showQrSourceDialog = false
                            cameraPermLauncher.launch(Manifest.permission.CAMERA)
                        }
                    )
                    CartoonButton(
                        text = "从相册选择二维码",
                        leadingIcon = Icons.Rounded.PhotoLibrary,
                        containerColor = CrateColors.KraftPaperSurface,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            showQrSourceDialog = false
                            qrImagePicker.launch("image/*")
                        }
                    )
                }
            },
            confirmButton = {},
            dismissButton = {
                CartoonButton(
                    text = "取消",
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = { showQrSourceDialog = false }
                )
            }
        )
    }

    val qrBitmap = remember(lan.isReceiving, lan.localIp, lan.listenPort, lan.pairingCode) {
        if (lan.isReceiving) onGenerateLanQr() else null
    }

    // 0. 2.5D 等距工坊实时局域网雷达搜索、连接握手、高速飞渡与自动重连动画舞台。
    TransferBeamCanvas(
        isScanning = lan.isScanning,
        isConnecting = lan.isConnecting,
        isTransferring = lan.isSending || (lan.isReceiving && lan.bytesTransferred > 0L),
        isReceiving = lan.isReceiving && !lan.isSending,
        isFtpMode = false,
        isReconnecting = lan.isReconnecting,
        reconnectAttempt = lan.reconnectAttempt,
        maxReconnectAttempts = lan.maxReconnectAttempts,
        peerLabel = lan.pinnedPeer?.deviceName.orEmpty().ifBlank { targetHost },
        progressFraction = lan.progressFraction,
        speedBytesPerSec = lan.displaySpeedBytesPerSec,
        modifier = Modifier
            .fillMaxWidth()
            .height(172.dp)
    )

    // Android 17+ 本地网络权限缺失提示卡片（未授权时 NSD/UDP/TCP 均会被系统拦截）。
    if (RuntimePermissionHelper.requiresLocalNetworkPermission() && !localNetworkGranted) {
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.DangerRedLight,
            borderColor = scheme.error,
            contentPadding = PaddingValues(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = "缺少本地网络权限",
                        tint = scheme.onErrorContainer
                    )
                    Text(
                        text = "需要“访问本地网络”权限",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                        color = scheme.onErrorContainer
                    )
                }
                Text(
                    text = "Android 17 起必须授予本地网络权限，才能自动发现附近设备并通过扫码直连传输文件。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onErrorContainer
                )
                CartoonButton(
                    text = "立即授权本地网络",
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.fillMaxWidth(),
                    shadowOffset = 2.dp,
                    onClick = { runWithLocalNetworkPermission { /* 授权成功后自动隐藏本提示卡片 */ } }
                )
            }
        }
    }

    val pinnedPeer = lan.pinnedPeer

    // ① 选择要发送的备份归档（自然操作流程第一步）。
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = CrateColors.CreamCard,
        contentPadding = PaddingValues(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "① 选择要发送的备份归档",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
            )
            SelectedTransferArchivesCard(
                sessionDate = confirmedSessionDate,
                sessionLabel = confirmedSessionLabel,
                selectedArchives = confirmedArchives,
                onOpenPicker = onOpenPicker
            )
        }
    }

    // ② 选择目标设备（已固定置顶 + 自动发现列表 + 扫码配对入口）。
    if (pinnedPeer != null) {
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.StampGreenLight,
            borderColor = scheme.primary,
            contentPadding = PaddingValues(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                            imageVector = Icons.Rounded.PushPin,
                            contentDescription = "已固定设备",
                            tint = semantics.onSuccessContainer,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "已固定：${pinnedPeer.deviceName}",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Black),
                            color = semantics.onSuccessContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    val statusChipText = when {
                        lan.isProbingPeer -> "探测中..."
                        pinnedPeer.reachable == true && pinnedPeer.latencyMs != null -> "在线 ${pinnedPeer.latencyMs}ms"
                        pinnedPeer.reachable == false -> "端口未响应"
                        else -> "已固定"
                    }
                    CartoonChip(
                        text = statusChipText,
                        containerColor = if (pinnedPeer.reachable == false) {
                            CrateColors.DangerRedLight
                        } else {
                            CrateColors.CreamCard
                        }
                    )
                }
                Text(
                    text = "${pinnedPeer.host}:${pinnedPeer.port} · " + if (targetPairingCode.isBlank()) {
                        "免配对码直连"
                    } else {
                        "已固定配对码 $targetPairingCode"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = semantics.onSuccessContainer
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CartoonButton(
                        text = "连通性检测",
                        leadingIcon = Icons.Rounded.Refresh,
                        containerColor = CrateColors.CreamCard,
                        modifier = Modifier.weight(1f),
                        shadowOffset = 2.dp,
                        onClick = { onProbeLanPeer(pinnedPeer) }
                    )
                    CartoonButton(
                        text = "取消固定",
                        leadingIcon = Icons.Rounded.Close,
                        containerColor = CrateColors.DangerRedLight,
                        modifier = Modifier.weight(1f),
                        shadowOffset = 2.dp,
                        onClick = onUnpinLanPeer
                    )
                }
            }
        }
    }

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
                    text = "② 局域网设备发现 (${lan.discoveredPeers.size})",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CartoonChip(
                        text = "扫码",
                        icon = Icons.Rounded.QrCodeScanner,
                        containerColor = CrateColors.StampGreenLight,
                        onClick = { showQrSourceDialog = true }
                    )
                    CartoonChip(
                        text = if (lan.isScanning) "停止" else "扫描",
                        icon = if (lan.isScanning) Icons.Rounded.Stop else Icons.Rounded.Radar,
                        containerColor = if (lan.isScanning) CrateColors.DangerRedLight else CrateColors.TapeAmber,
                        onClick = if (lan.isScanning) {
                            onStopLanScan
                        } else {
                            { runWithLocalNetworkPermission(onStartLanScan) }
                        }
                    )
                }
            }

            if (lan.discoveredPeers.isEmpty()) {
                Text(
                    text = if (lan.isScanning) {
                        "正在自动搜索附近已开启接收的局域网设备..."
                    } else {
                        "点击「扫描」自动发现附近接收设备，或直接「扫码」配对。"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant
                )
            } else {
                lan.discoveredPeers.forEach { peer ->
                    val isPinned = pinnedPeer?.host == peer.host && pinnedPeer.port == peer.port
                    val shape = RoundedCornerShape(12.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(if (isPinned) scheme.primaryContainer.copy(alpha = 0.45f) else scheme.surfaceContainer)
                            .border(if (isPinned) 2.dp else 1.dp, if (isPinned) scheme.primary else semantics.borderColor, shape)
                            .clickable {
                                if (isPinned) {
                                    onUnpinLanPeer()
                                } else {
                                    onPinLanPeer(peer)
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text(
                                text = peer.deviceName,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                                color = scheme.onSurface
                            )
                            Text(
                                text = "${peer.host}:${peer.port}",
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                TransferTinyBadge(
                                    text = peer.source.ifBlank { "局域网发现" },
                                    bg = if (peer.source == "二维码") CrateColors.TapeAmber else CrateColors.StampGreenLight,
                                    fg = if (peer.source == "二维码") CrateColors.InkOutline else semantics.onSuccessContainer
                                )
                                if (peer.directConnectSupported || peer.source != "手动") {
                                    TransferTinyBadge(
                                        text = "免密直连",
                                        bg = semantics.cyanContainer,
                                        fg = semantics.onCyanContainer
                                    )
                                }
                                if (peer.reachable == true && peer.latencyMs != null) {
                                    TransferTinyBadge(
                                        text = "在线 ${peer.latencyMs}ms",
                                        bg = semantics.successContainer,
                                        fg = semantics.onSuccessContainer
                                    )
                                } else if (peer.reachable == false) {
                                    TransferTinyBadge(
                                        text = "未响应",
                                        bg = CrateColors.DangerRedLight,
                                        fg = scheme.onErrorContainer
                                    )
                                }
                            }
                        }
                        CartoonChip(
                            text = if (isPinned) "已固定" else "点选固定",
                            icon = if (isPinned) Icons.Rounded.PushPin else null,
                            containerColor = if (isPinned) CrateColors.TapeAmber else CrateColors.StampGreenLight
                        )
                    }
                }
            }
        }
    }

    // ③ 开始发送与实时稳定速率进度卡片。
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = CrateColors.CreamCard,
        contentPadding = PaddingValues(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "③ 开始发送与实时进度",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = targetHost,
                    onValueChange = onUpdateLanTargetHost,
                    label = { Text("对端 IP") },
                    singleLine = true,
                    modifier = Modifier.weight(1.4f),
                    shape = RoundedCornerShape(12.dp)
                )
                OutlinedTextField(
                    value = targetPortText,
                    onValueChange = { raw ->
                        val digits = raw.filter(Char::isDigit).take(5)
                        targetPortText = digits
                        digits.toIntOrNull()?.takeIf { it in 1..65535 }?.let(onUpdateLanTargetPort)
                    },
                    label = { Text("端口") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(0.8f),
                    shape = RoundedCornerShape(12.dp)
                )
            }

            OutlinedTextField(
                value = targetPairingCode,
                onValueChange = onUpdateLanTargetPairingCode,
                label = { Text("6 位配对码（选发现设备可留空免密直连）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                trailingIcon = {
                    if (targetPairingCode.isNotEmpty()) {
                        IconButton(onClick = onClearLanTargetPairingCode) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "清除配对码"
                            )
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )

            if (lan.isSending || lan.isReceiving || lan.statusMessage.isNotBlank()) {
                TransferProgressBox(
                    progressFraction = lan.progressFraction,
                    bytesTransferred = lan.bytesTransferred,
                    totalBytes = lan.totalBytes,
                    speedBytesPerSec = lan.displaySpeedBytesPerSec,
                    statusMessage = lan.statusMessage
                )
            }

            if (lan.isSending) {
                CartoonButton(
                    text = "停止发送",
                    leadingIcon = Icons.Rounded.Stop,
                    containerColor = CrateColors.DangerRed,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onCancelLanSend
                )
            } else {
                CartoonButton(
                    text = if (confirmedArchives.isNotEmpty()) {
                        if (targetPairingCode.isBlank()) {
                            "免密直连发送 (${confirmedArchives.size})"
                        } else {
                            "开始局域网发送 (${confirmedArchives.size})"
                        }
                    } else {
                        "请先选择要传输的备份归档"
                    },
                    leadingIcon = Icons.AutoMirrored.Rounded.Send,
                    enabled = confirmedArchives.isNotEmpty() && targetHost.isNotBlank(),
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val portInt = targetPortText.toIntOrNull()?.takeIf { it in 1..65535 } ?: lan.targetPort
                        runWithLocalNetworkPermission {
                            onSendArchivesToLanPeer(
                                confirmedArchives,
                                targetHost.trim(),
                                portInt,
                                targetPairingCode.trim()
                            )
                        }
                    }
                )
            }
        }
    }

    // 4. 可选：Wi-Fi Direct 点对点直连加速通道（默认关闭，按需开启绕开路由器双跳）。
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = CrateColors.KraftPaperSurface,
        contentPadding = PaddingValues(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Wi-Fi Direct 点对点直连（可选）",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                    )
                    Text(
                        text = "默认关闭；开启后可绕开路由器双跳，进一步提升传输带宽上限",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = lan.wifiDirectEnabled,
                    onCheckedChange = { wantEnable ->
                        if (!wantEnable) {
                            onUpdateWifiDirectEnabled(false)
                        } else {
                            val activity = RuntimePermissionHelper.findMainActivity(context)
                            if (activity != null) {
                                activity.ensureWifiDirectPermissions { granted ->
                                    if (granted) {
                                        onUpdateWifiDirectEnabled(true)
                                    } else {
                                        onLocalNetworkPermissionDenied()
                                    }
                                }
                            } else {
                                onUpdateWifiDirectEnabled(true)
                            }
                        }
                    }
                )
            }

            if (lan.wifiDirectEnabled) {
                Text(
                    text = lan.wifiDirectStatus,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (lan.wifiDirectConnected) semantics.onSuccessContainer else scheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CartoonButton(
                        text = "建组等待接收",
                        containerColor = CrateColors.CreamCard,
                        modifier = Modifier.weight(1f),
                        shadowOffset = 2.dp,
                        onClick = onCreateWifiDirectGroup
                    )
                    CartoonButton(
                        text = "搜索直连设备",
                        containerColor = CrateColors.TapeAmber,
                        modifier = Modifier.weight(1f),
                        shadowOffset = 2.dp,
                        onClick = onDiscoverWifiDirectPeers
                    )
                }
                lan.wifiDirectPeers.forEach { p2pPeer ->
                    val shape = RoundedCornerShape(10.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(CrateColors.CreamCard)
                            .border(1.dp, semantics.borderColor, shape)
                            .clickable {
                                onConnectWifiDirectPeer(p2pPeer.deviceAddress, p2pPeer.deviceName)
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(p2pPeer.deviceName, style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = p2pPeer.deviceAddress,
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant
                            )
                        }
                        CartoonChip(text = p2pPeer.statusLabel, containerColor = CrateColors.StampGreenLight)
                    }
                }
            }
        }
    }

    // 5. 本机作为接收端（置底收口，不打断发送主路径）。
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "本机地址：${lan.localIp.ifBlank { "获取中..." }}:${lan.listenPort}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "配对码：${lan.pairingCode.ifBlank { "------" }}",
                                style = MaterialTheme.typography.headlineMedium.copy(
                                    color = scheme.primary,
                                    fontWeight = FontWeight.Black,
                                    fontFeatureSettings = "tnum"
                                )
                            )
                            IconButton(onClick = onRegenerateLanPairingCode) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "刷新本机配对码",
                                    tint = scheme.primary
                                )
                            }
                        }
                        Text(
                            text = if (lan.allowDirectLan) {
                                "已开启免密直连：同局域网设备点击即可直传，也可扫码"
                            } else {
                                "已启用配对码校验：另一台设备需扫码或输入上方 6 位码"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant
                        )
                    }
                    if (qrBitmap != null) {
                        Spacer(modifier = Modifier.width(10.dp))
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "局域网配对二维码",
                            modifier = Modifier
                                .size(92.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .border(1.5.dp, semantics.borderColor, RoundedCornerShape(12.dp))
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "允许免配对码直连（同局域网）",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = scheme.onSurface
                    )
                    Text(
                        text = "开启后，对端直接点选发现的本机即可传输，无需输入配对码",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = lan.allowDirectLan,
                    onCheckedChange = onUpdateAllowDirectLan
                )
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
                onClick = if (lan.isReceiving) {
                    onStopLanReceiver
                } else {
                    { runWithLocalNetworkPermission(onStartLanReceiver) }
                }
            )
        }
    }
}

/**
 * Tab 2：云端 / NAS 远程备份内容区（支持 WebDAV / SFTP / SMB (NAS) / FTP 四协议与断点续传）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteCloudAndFtpTabContent(
    uiState: CrateBackupUiState,
    confirmedSessionDate: String,
    confirmedSessionLabel: String,
    confirmedArchives: List<ArchiveRecord>,
    onOpenPicker: () -> Unit,
    onUpdateFtpConfig: (FtpConfig) -> Unit,
    onTestFtpConnection: () -> Unit,
    onUploadArchivesToFtp: (List<ArchiveRecord>) -> Unit,
    onDownloadFromFtp: (String) -> Unit,
    onUpdateCloudConfig: (CloudRemoteConfig) -> Unit,
    onTestCloudConnection: () -> Unit,
    onUploadArchivesToCloud: (List<ArchiveRecord>) -> Unit,
    onDownloadFromCloud: (String) -> Unit
) {
    // 0=WebDAV, 1=SFTP, 2=SMB(NAS), 3=FTP
    var protocolIdx by rememberSaveable {
        mutableIntStateOf(
            when (uiState.settings.cloudConfig.protocol) {
                CloudProtocol.WEBDAV -> 0
                CloudProtocol.SFTP -> 1
                CloudProtocol.SMB -> 2
            }
        )
    }
    val protocolChoices = listOf("WebDAV", "SFTP", "SMB (NAS)", "FTP")

    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        protocolChoices.forEachIndexed { idx, label ->
            CartoonChip(
                text = label,
                containerColor = if (protocolIdx == idx) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                onClick = {
                    protocolIdx = idx
                    if (idx in 0..2) {
                        val proto = CloudProtocol.entries[idx]
                        onUpdateCloudConfig(
                            uiState.settings.cloudConfig.copy(
                                protocol = proto,
                                port = proto.defaultPort
                            )
                        )
                    }
                }
            )
        }
    }

    if (protocolIdx == 3) {
        FtpBackupTabContent(
            uiState = uiState,
            confirmedSessionDate = confirmedSessionDate,
            confirmedSessionLabel = confirmedSessionLabel,
            confirmedArchives = confirmedArchives,
            onOpenPicker = onOpenPicker,
            onUpdateFtpConfig = onUpdateFtpConfig,
            onTestFtpConnection = onTestFtpConnection,
            onUploadArchivesToFtp = onUploadArchivesToFtp,
            onDownloadFromFtp = onDownloadFromFtp
        )
        return
    }

    val cfg = uiState.settings.cloudConfig
    val cloud = uiState.cloudState
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val activeProtocol = CloudProtocol.entries[protocolIdx.coerceIn(0, 2)]

    var host by remember(cfg.host, activeProtocol) { mutableStateOf(cfg.host) }
    var port by remember(cfg.port, activeProtocol) { mutableStateOf(cfg.port.toString()) }
    var username by remember(cfg.username) { mutableStateOf(cfg.username) }
    var password by remember(cfg.password) { mutableStateOf(cfg.password) }
    var remotePath by remember(cfg.remotePath) { mutableStateOf(cfg.remotePath) }
    var useTls by remember(cfg.useTls) { mutableStateOf(cfg.useTls) }
    var pwdVisible by remember { mutableStateOf(false) }
    var remoteDownloadName by rememberSaveable { mutableStateOf("") }

    TransferBeamCanvas(
        isScanning = false,
        isTransferring = cloud.isTransferring,
        isReceiving = false,
        isFtpMode = true,
        speedBytesPerSec = cloud.speedBytesPerSec,
        modifier = Modifier
            .fillMaxWidth()
            .height(104.dp)
    )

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
                    text = "${activeProtocol.label} 远程服务器配置",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                )
                if (cloud.hasResumeCheckpoint) {
                    CartoonChip(text = "支持断点续传", containerColor = CrateColors.StampGreenLight)
                }
            }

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
                value = remotePath,
                onValueChange = { remotePath = it },
                label = { Text(if (activeProtocol == CloudProtocol.SMB) "共享路径（如 /Backup）" else "远程目录") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )

            if (activeProtocol == CloudProtocol.WEBDAV) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("启用 HTTPS 安全连接", style = MaterialTheme.typography.titleMedium)
                    Switch(
                        checked = useTls,
                        onCheckedChange = { enabled ->
                            useTls = enabled
                            // 仅在当前仍为默认端口（80/443）时自动联动切换，保留用户自定义端口。
                            val currentPort = port.toIntOrNull() ?: 0
                            port = WebDavEndpoint.togglePortForTls(currentPort, enabled).toString()
                        }
                    )
                }
            }

            if (cloud.lastTestMessage.isNotBlank()) {
                Text(
                    text = cloud.lastTestMessage,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (cloud.lastTestSuccess == true) semantics.onSuccessContainer else scheme.error
                )
            }

            val currentConfig = {
                CloudRemoteConfig(
                    protocol = activeProtocol,
                    host = host.trim(),
                    port = port.toIntOrNull() ?: activeProtocol.defaultPort,
                    username = username.trim(),
                    password = password,
                    remotePath = remotePath.trim().ifBlank { "/CrateBackup" },
                    useTls = useTls
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CartoonButton(
                    text = "保存配置",
                    leadingIcon = Icons.Rounded.Save,
                    containerColor = CrateColors.KraftPaperSurface,
                    modifier = Modifier.weight(1f),
                    onClick = { onUpdateCloudConfig(currentConfig()) }
                )
                CartoonButton(
                    text = if (cloud.isTesting) "测试中..." else "测试连接",
                    leadingIcon = Icons.Rounded.Verified,
                    enabled = !cloud.isTesting && host.isNotBlank(),
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onUpdateCloudConfig(currentConfig())
                        onTestCloudConnection()
                    }
                )
            }
        }
    }

    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = CrateColors.CreamCard,
        contentPadding = PaddingValues(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "批量上传 / 下载归档（支持断点续传）",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
            )
            SelectedTransferArchivesCard(
                sessionDate = confirmedSessionDate,
                sessionLabel = confirmedSessionLabel,
                selectedArchives = confirmedArchives,
                onOpenPicker = onOpenPicker
            )
            CartoonButton(
                text = if (cloud.isTransferring) {
                    "传输中..."
                } else if (confirmedArchives.isNotEmpty()) {
                    "上传至 ${activeProtocol.label} (${confirmedArchives.size})"
                } else {
                    "请先选择要传输的备份归档"
                },
                leadingIcon = Icons.Rounded.CloudUpload,
                enabled = !cloud.isTransferring && confirmedArchives.isNotEmpty() && host.isNotBlank(),
                containerColor = CrateColors.TapeAmber,
                modifier = Modifier.fillMaxWidth(),
                onClick = { onUploadArchivesToCloud(confirmedArchives) }
            )
            OutlinedTextField(
                value = remoteDownloadName,
                onValueChange = { remoteDownloadName = it },
                label = { Text("远程归档文件名") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )
            CartoonButton(
                text = "从 ${activeProtocol.label} 下载归档",
                leadingIcon = Icons.Rounded.CloudDownload,
                enabled = !cloud.isTransferring && remoteDownloadName.isNotBlank() && host.isNotBlank(),
                containerColor = CrateColors.KraftPaperSurface,
                modifier = Modifier.fillMaxWidth(),
                onClick = { onDownloadFromCloud(remoteDownloadName.trim()) }
            )
            if (cloud.isTransferring || cloud.statusMessage.isNotBlank()) {
                TransferProgressBox(
                    progressFraction = cloud.progressFraction,
                    bytesTransferred = cloud.bytesTransferred,
                    totalBytes = cloud.totalBytes,
                    speedBytesPerSec = cloud.speedBytesPerSec,
                    statusMessage = cloud.statusMessage
                )
            }
        }
    }
}

/**
 * FTP 协议子视图（复用完整两步归档选择器）。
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
                text = formatSteadySpeed(speedBytesPerSec),
                style = MaterialTheme.typography.labelLarge.copy(
                    fontFeatureSettings = "tnum"
                ),
                color = scheme.primary
            )
            Text(
                text = "${formatBytes(bytesTransferred)} / ${formatBytes(totalBytes)}",
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFeatureSettings = "tnum"
                ),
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
            val isFailure = statusMessage.contains("失败") ||
                statusMessage.contains("拦截") ||
                statusMessage.contains("超时") ||
                statusMessage.contains("拒绝") ||
                statusMessage.contains("无法") ||
                statusMessage.contains("中断") ||
                statusMessage.contains("未授予")
            Text(
                text = statusMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = if (isFailure) scheme.error else scheme.onSurfaceVariant
            )
        }
    }
}
