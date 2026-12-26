package io.cratebackup.app.ui.screens

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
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
import androidx.compose.material.icons.rounded.VideoLibrary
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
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
import io.cratebackup.app.ui.components.formatTimestamp
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import io.cratebackup.app.viewmodel.CrateBackupUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 日志标签，用于诊断选图二维码解码失败等传输页异常。 */
private const val TRANSFER_HUB_TAG = "CrateBackup.TransferHub"

/** 相册二维码图片解码采样目标长边（像素），兼顾识别清晰度与防 OOM。 */
private const val MAX_QR_SAMPLE_EDGE_PX = 1280

/** 退出动画结束后延迟回收二维码位图的额外安全缓冲（毫秒），避免渲染线程读到已回收位图。 */
private const val QR_RECYCLE_GRACE_MS = 100L

/** 字符串集合的 `rememberSaveable` 序列化器，保证旋转或进程重建后选择状态不丢失。 */
private val StringSetSaver: Saver<Set<String>, ArrayList<String>> = Saver(
    save = { ArrayList(it) },
    restore = { it.toSet() }
)

/**
 * 云端远程协议的页面草稿快照，按协议独立保留编辑内容，避免切换标签时互相覆盖或误改已保存配置。
 */
private data class CloudProtocolDraft(
    val host: String,
    val port: String,
    val username: String,
    val password: String,
    val remotePath: String,
    val useTls: Boolean
) {
    /**
     * 将当前协议草稿转换为不可变 [CloudRemoteConfig] 模型。
     *
     * @param protocol 当前编辑的目标协议。
     * @return 去除首尾空白并回退默认端口与路径后的配置快照。
     */
    fun toConfig(protocol: CloudProtocol): CloudRemoteConfig = CloudRemoteConfig(
        protocol = protocol,
        host = host.trim(),
        port = port.toIntOrNull() ?: protocol.defaultPort,
        username = username.trim(),
        password = password,
        remotePath = remotePath.trim().ifBlank { "/CrateBackup" },
        useTls = useTls
    )

    companion object {
        /**
         * 基于持久化 [CloudRemoteConfig] 创建页面草稿对象。
         *
         * @param config 已保存的云端配置。
         * @return 对应的表单草稿快照。
         */
        fun fromConfig(config: CloudRemoteConfig): CloudProtocolDraft = CloudProtocolDraft(
            host = config.host,
            port = config.port.toString(),
            username = config.username,
            password = config.password,
            remotePath = config.remotePath,
            useTls = config.useTls
        )
    }
}

/**
 * 计算图片解码所需的 2 的幂次采样率，避免大图直接解码引发主线程卡顿或 OOM。
 *
 * @param width 原始图片宽度（像素）。
 * @param height 原始图片高度（像素）。
 * @param maxEdgePx 期望的目标长边基准（像素）。
 * @return 不小于 1 的 `inSampleSize` 采样系数。
 */
private fun calculateQrInSampleSize(
    width: Int,
    height: Int,
    maxEdgePx: Int = MAX_QR_SAMPLE_EDGE_PX
): Int {
    var sampleSize = 1
    val maxEdge = maxOf(width, height)
    while (maxEdge / (sampleSize * 2) >= maxEdgePx) {
        sampleSize *= 2
    }
    return sampleSize
}

/**
 * 在后台线程安全读取并采样解码相册中的二维码图片，解码完成后立即回收临时位图。
 *
 * @param context Android 上下文，用于访问 `ContentResolver`。
 * @param uri 用户选中的图片 URI。
 * @return 成功返回识别到的文本（未检出二维码时为 `null`）；读取或解码异常时返回失败结果。
 */
private fun decodeQrTextFromUri(context: Context, uri: Uri): Result<String?> {
    return try {
        val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsOpened = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOptions)
            true
        } ?: false
        if (!boundsOpened || boundsOptions.outWidth <= 0 || boundsOptions.outHeight <= 0) {
            Log.w(TRANSFER_HUB_TAG, "读取二维码图片尺寸失败: w=${boundsOptions.outWidth}, h=${boundsOptions.outHeight}")
            return Result.failure(IllegalStateException("无法读取图片尺寸"))
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = calculateQrInSampleSize(boundsOptions.outWidth, boundsOptions.outHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
        } ?: run {
            Log.w(TRANSFER_HUB_TAG, "解码二维码图片返回空位图")
            return Result.failure(IllegalStateException("无法解码图片内容"))
        }

        val decoded = try {
            QrCodeHelper.decodeQrFromBitmap(bitmap)
        } finally {
            recycleBitmapSafely(bitmap)
        }
        Result.success(decoded)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // 仅记录异常类型与原因，不输出 URI 明文或配对码等敏感载荷。
        Log.w(TRANSFER_HUB_TAG, "相册二维码识别异常: ${e.javaClass.simpleName}: ${e.message}")
        Result.failure(e)
    }
}

/**
 * 安全回收非空且尚未回收的 [Bitmap]，避免重复回收异常影响主流程。
 *
 * @param bitmap 待回收位图，允许为空。
 */
private fun recycleBitmapSafely(bitmap: Bitmap?) {
    if (bitmap != null && !bitmap.isRecycled) {
        runCatching { bitmap.recycle() }
    }
}

/**
 * 延迟至离场帧绘制完成后回收二维码位图，兼顾内存释放与防止 HWUI 读取已回收内存。
 *
 * @param bitmap 待回收的二维码位图。
 */
private fun scheduleBitmapRecycle(bitmap: Bitmap) {
    val delayMs = MotionTokens.DURATION_STANDARD.toLong() + QR_RECYCLE_GRACE_MS
    val scheduled = runCatching {
        Handler(Looper.getMainLooper()).postDelayed({ recycleBitmapSafely(bitmap) }, delayMs)
    }.getOrDefault(false)
    if (!scheduled) {
        recycleBitmapSafely(bitmap)
    }
}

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
    val reducedMotion = rememberReducedMotionEnabled()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val tabs = listOf("局域网一键换机", "云端 / NAS")
    val lanScrollState = rememberScrollState()
    val remoteScrollState = rememberScrollState()

    // 两步式传输归档选择器状态（使用 rememberSaveable 与批次标签/日期保持生命周期同步）。
    var pickerStep by rememberSaveable { mutableStateOf(TransferPickerStep.CLOSED) }
    var browsingSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var draftSelectedIds by rememberSaveable(stateSaver = StringSetSaver) {
        mutableStateOf(emptySet())
    }

    var confirmedSessionLabel by rememberSaveable { mutableStateOf("") }
    var confirmedSessionDate by rememberSaveable { mutableStateOf("") }
    var confirmedArchiveIds by rememberSaveable(stateSaver = StringSetSaver) {
        mutableStateOf(emptySet())
    }

    val confirmedArchives = remember(uiState.archives, confirmedArchiveIds) {
        uiState.archives.filter { it.id in confirmedArchiveIds }
    }

    // 选择器开启时拦截返回键，逐级回退（选应用 -> 选批次 -> 主传输页）。
    BackHandler(enabled = pickerStep != TransferPickerStep.CLOSED) {
        pickerStep = when (pickerStep) {
            TransferPickerStep.PICK_APPS -> TransferPickerStep.PICK_SESSION
            TransferPickerStep.PICK_SESSION -> TransferPickerStep.CLOSED
            TransferPickerStep.CLOSED -> TransferPickerStep.CLOSED
        }
    }

    AnimatedContent(
        targetState = pickerStep,
        modifier = Modifier.fillMaxSize(),
        transitionSpec = {
            MotionTokens.directionalHorizontalSlideSpec(
                forward = targetState.ordinal >= initialState.ordinal,
                reducedMotion = reducedMotion
            )
        },
        label = "transferPickerStep"
    ) { step ->
        when (step) {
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
                val activeSession = remember(uiState.backupSessions, browsingSessionId) {
                    uiState.backupSessions.firstOrNull { it.sessionId == browsingSessionId }
                }
                val isSessionMissing = activeSession == null
                // 禁止在组合阶段直接回写状态，改为副作用安全回退至批次选择页。
                LaunchedEffect(browsingSessionId, isSessionMissing) {
                    if (isSessionMissing && pickerStep == TransferPickerStep.PICK_APPS) {
                        pickerStep = TransferPickerStep.PICK_SESSION
                    }
                }
                if (activeSession == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(scheme.background)
                    )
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

            TransferPickerStep.CLOSED -> {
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

                    // 双段式顶部分段选择器（局域网互传 / 云端 / NAS）。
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

                    // 分段内容区：独立保存两个标签的滚动位置并启用方向性滑动过渡。
                    AnimatedContent(
                        targetState = selectedTab,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        transitionSpec = {
                            MotionTokens.directionalHorizontalSlideSpec(
                                forward = targetState >= initialState,
                                reducedMotion = reducedMotion
                            )
                        },
                        label = "transferHubTab"
                    ) { tab ->
                        val tabScrollState = if (tab == 0) lanScrollState else remoteScrollState
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(tabScrollState)
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            if (tab == 0) {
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
            }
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
    val reducedMotion = rememberReducedMotionEnabled()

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
                val rowColorSpec = MotionTokens.colorSpec(
                    durationMillis = MotionTokens.DURATION_FAST,
                    reducedMotion = reducedMotion
                )
                val rowBg by animateColorAsState(
                    targetValue = if (checked) {
                        scheme.primaryContainer.copy(alpha = 0.45f)
                    } else {
                        scheme.surfaceContainerLow
                    },
                    animationSpec = rowColorSpec,
                    label = "pickerRowBg"
                )
                val rowBorderColor by animateColorAsState(
                    targetValue = if (isMd3) {
                        if (checked) scheme.primary.copy(alpha = 0.6f) else Color.Transparent
                    } else {
                        semantics.borderColor
                    },
                    animationSpec = rowColorSpec,
                    label = "pickerRowBorder"
                )
                val checkboxBg by animateColorAsState(
                    targetValue = if (checked) semantics.accentContainer else scheme.background,
                    animationSpec = rowColorSpec,
                    label = "pickerCheckBg"
                )
                val checkboxBorder by animateColorAsState(
                    targetValue = if (checked) scheme.primary else semantics.borderColor,
                    animationSpec = rowColorSpec,
                    label = "pickerCheckBorder"
                )
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .clickable { onToggleArchive(archive.id) },
                    shape = shape,
                    color = rowBg,
                    border = if (isMd3) {
                        if (rowBorderColor.alpha > 0f) BorderStroke(1.2.dp, rowBorderColor) else null
                    } else {
                        BorderStroke(1.5.dp, rowBorderColor)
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
                                ExtendedDataType.VIDEOS -> Icons.Rounded.VideoLibrary
                                @Suppress("DEPRECATION")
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
                            val subtitleText = if (archive.isExtendedData) {
                                val typeLabel = archive.extendedDataType?.label ?: "扩展数据"
                                if (archive.versionName.isNotBlank()) {
                                    "$typeLabel · v${archive.versionName}"
                                } else {
                                    typeLabel
                                }
                            } else {
                                "v${archive.versionName} · ${archive.packageName}"
                            }
                            Text(
                                text = subtitleText,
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
                                    .background(checkboxBg)
                                    .border(1.5.dp, checkboxBorder, boxShape),
                                contentAlignment = Alignment.Center
                            ) {
                                androidx.compose.animation.AnimatedVisibility(
                                    visible = checked,
                                    enter = MotionTokens.badgePopEnter(reducedMotion),
                                    exit = MotionTokens.badgePopExit(reducedMotion)
                                ) {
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
                    AnimatedContent(
                        targetState = selectedCount,
                        transitionSpec = {
                            MotionTokens.metricTickerSpec(
                                forward = targetState >= initialState,
                                reducedMotion = reducedMotion
                            )
                        },
                        label = "pickerSelectedCount"
                    ) { count ->
                        Text(
                            text = "已选 $count / ${session.archives.size} 个应用",
                            style = MaterialTheme.typography.titleMedium.copy(
                                color = scheme.onSurface,
                                fontWeight = FontWeight.ExtraBold,
                                fontFeatureSettings = "tnum"
                            )
                        )
                    }
                    AnimatedContent(
                        targetState = selectedBytes,
                        transitionSpec = {
                            MotionTokens.metricTickerSpec(
                                forward = targetState >= initialState,
                                reducedMotion = reducedMotion
                            )
                        },
                        label = "pickerSelectedBytes"
                    ) { bytes ->
                        Text(
                            text = "共 ${formatBytes(bytes)}",
                            style = MaterialTheme.typography.labelLarge.copy(
                                color = scheme.primary,
                                fontWeight = FontWeight.ExtraBold,
                                fontFeatureSettings = "tnum"
                            )
                        )
                    }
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
    val coroutineScope = rememberCoroutineScope()
    val lan = uiState.lanState
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val reducedMotion = rememberReducedMotionEnabled()

    val latestStopLanScan by rememberUpdatedState(onStopLanScan)
    val latestIsScanning by rememberUpdatedState(lan.isScanning)
    val latestHasActiveTransfer by rememberUpdatedState(lan.isSending || lan.isReceiving)
    DisposableEffect(Unit) {
        onDispose {
            // 仅在仍处于扫描态且无进行中收发任务时自动停止发现，避免切页中断传输。
            if (latestIsScanning && !latestHasActiveTransfer) {
                latestStopLanScan()
            }
        }
    }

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

    // 从相册选择配对二维码图片并在后台线程采样解码，完成后回收位图并反馈异常提示。
    val qrImagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            coroutineScope.launch {
                val appContext = context.applicationContext
                val decodeResult = withContext(Dispatchers.IO) {
                    decodeQrTextFromUri(appContext, uri)
                }
                decodeResult.onSuccess { decoded ->
                    if (!decoded.isNullOrBlank()) {
                        applyDecodedQr(decoded)
                    } else {
                        Toast.makeText(context, "未在图片中识别到有效的二维码", Toast.LENGTH_SHORT).show()
                    }
                }.onFailure {
                    Toast.makeText(context, "读取二维码图片失败，请重试", Toast.LENGTH_SHORT).show()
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

    // 在后台线程异步生成本机配对二维码，退场或更换时延后回收旧位图以防绘制竞态与内存泄漏。
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    val latestGenerateLanQr by rememberUpdatedState(onGenerateLanQr)
    LaunchedEffect(lan.isReceiving, lan.localIp, lan.listenPort, lan.pairingCode) {
        if (!lan.isReceiving) {
            val previous = qrBitmap
            if (previous != null) {
                delay(MotionTokens.DURATION_STANDARD.toLong() + QR_RECYCLE_GRACE_MS)
                qrBitmap = null
                withFrameNanos { }
                recycleBitmapSafely(previous)
            }
            return@LaunchedEffect
        }
        val generated = withContext(Dispatchers.Default) {
            val bmp = latestGenerateLanQr()
            if (!isActive && bmp != null) {
                recycleBitmapSafely(bmp)
                null
            } else {
                bmp
            }
        }
        val previous = qrBitmap
        qrBitmap = generated
        if (previous != null && previous !== generated) {
            withFrameNanos { }
            recycleBitmapSafely(previous)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            val exiting = qrBitmap
            qrBitmap = null
            if (exiting != null) {
                scheduleBitmapRecycle(exiting)
            }
        }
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
    AnimatedVisibility(
        visible = RuntimePermissionHelper.requiresLocalNetworkPermission() && !localNetworkGranted,
        enter = MotionTokens.expandCollapseEnter(reducedMotion),
        exit = MotionTokens.expandCollapseExit(reducedMotion)
    ) {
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
    var lastPinnedPeer by remember { mutableStateOf(pinnedPeer) }
    LaunchedEffect(pinnedPeer) {
        if (pinnedPeer != null) {
            lastPinnedPeer = pinnedPeer
        }
    }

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
    AnimatedVisibility(
        visible = pinnedPeer != null,
        enter = MotionTokens.expandCollapseEnter(reducedMotion),
        exit = MotionTokens.expandCollapseExit(reducedMotion)
    ) {
        val displayPinned = pinnedPeer ?: lastPinnedPeer ?: return@AnimatedVisibility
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
                            text = "已固定：${displayPinned.deviceName}",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Black),
                            color = semantics.onSuccessContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    val statusChipText = when {
                        lan.isProbingPeer -> "探测中..."
                        displayPinned.reachable == true && displayPinned.latencyMs != null -> "在线 ${displayPinned.latencyMs}ms"
                        displayPinned.reachable == false -> "端口未响应"
                        else -> "已固定"
                    }
                    CartoonChip(
                        text = statusChipText,
                        containerColor = if (displayPinned.reachable == false) {
                            CrateColors.DangerRedLight
                        } else {
                            CrateColors.CreamCard
                        }
                    )
                }
                Text(
                    text = "${displayPinned.host}:${displayPinned.port} · " + if (targetPairingCode.isBlank()) {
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
                        onClick = { onProbeLanPeer(displayPinned) }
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
        Column(
            modifier = Modifier.animateContentSize(
                animationSpec = if (reducedMotion) {
                    snap()
                } else {
                    spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    )
                }
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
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
                val peerColorSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion)
                val peerDpSpec = MotionTokens.dpSpec(reducedMotion = reducedMotion)
                lan.discoveredPeers.forEach { peer ->
                    key(peer.host, peer.port) {
                        val isPinned = pinnedPeer?.host == peer.host && pinnedPeer.port == peer.port
                        val shape = RoundedCornerShape(12.dp)
                        val rowBg by animateColorAsState(
                            targetValue = if (isPinned) {
                                scheme.primaryContainer.copy(alpha = 0.45f)
                            } else {
                                scheme.surfaceContainer
                            },
                            animationSpec = peerColorSpec,
                            label = "lanPeerBg"
                        )
                        val rowBorderColor by animateColorAsState(
                            targetValue = if (isPinned) scheme.primary else semantics.borderColor,
                            animationSpec = peerColorSpec,
                            label = "lanPeerBorderColor"
                        )
                        val rowBorderWidth by animateDpAsState(
                            targetValue = if (isPinned) 2.dp else 1.dp,
                            animationSpec = peerDpSpec,
                            label = "lanPeerBorderWidth"
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(rowBg)
                                .border(rowBorderWidth, rowBorderColor, shape)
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
                                        bg = if (peer.source == "二维码") {
                                            semantics.accentContainer
                                        } else {
                                            semantics.successContainer
                                        },
                                        fg = if (peer.source == "二维码") {
                                            semantics.onAccentContainer
                                        } else {
                                            semantics.onSuccessContainer
                                        }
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
                                            bg = scheme.errorContainer,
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

            AnimatedTransferProgressSection(
                visible = lan.isSending || lan.isReceiving || lan.statusMessage.isNotBlank(),
                progressFraction = lan.progressFraction,
                bytesTransferred = lan.bytesTransferred,
                totalBytes = lan.totalBytes,
                speedBytesPerSec = lan.displaySpeedBytesPerSec,
                statusMessage = lan.statusMessage,
                reducedMotion = reducedMotion
            )

            AnimatedContent(
                targetState = lan.isSending,
                transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                label = "lanSendStopAction"
            ) { sending ->
                if (sending) {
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

            AnimatedVisibility(
                visible = lan.wifiDirectEnabled,
                enter = MotionTokens.expandCollapseEnter(reducedMotion),
                exit = MotionTokens.expandCollapseExit(reducedMotion)
            ) {
                Column(
                    modifier = Modifier.animateContentSize(
                        animationSpec = if (reducedMotion) {
                            snap()
                        } else {
                            spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMediumLow
                            )
                        }
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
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
                        key(p2pPeer.deviceAddress) {
                            val shape = RoundedCornerShape(10.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(shape)
                                    .background(scheme.surfaceContainerLow)
                                    .border(1.dp, semantics.borderColor, shape)
                                    .clickable {
                                        onConnectWifiDirectPeer(p2pPeer.deviceAddress, p2pPeer.deviceName)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = p2pPeer.deviceName,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = scheme.onSurface
                                    )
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

            AnimatedVisibility(
                visible = lan.isReceiving,
                enter = MotionTokens.expandCollapseEnter(reducedMotion),
                exit = MotionTokens.expandCollapseExit(reducedMotion)
            ) {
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
                    val displayQr = qrBitmap?.takeIf { !it.isRecycled }
                    if (displayQr != null) {
                        Spacer(modifier = Modifier.width(10.dp))
                        Image(
                            bitmap = displayQr.asImageBitmap(),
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

            var retainedReceivedPath by remember { mutableStateOf(lan.lastReceivedPath.orEmpty()) }
            LaunchedEffect(lan.lastReceivedPath) {
                val path = lan.lastReceivedPath
                if (!path.isNullOrBlank()) {
                    retainedReceivedPath = path
                }
            }
            AnimatedVisibility(
                visible = !lan.lastReceivedPath.isNullOrBlank(),
                enter = MotionTokens.expandCollapseEnter(reducedMotion),
                exit = MotionTokens.expandCollapseExit(reducedMotion)
            ) {
                Text(
                    text = "最近接收：${lan.lastReceivedPath ?: retainedReceivedPath}",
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
    val reducedMotion = rememberReducedMotionEnabled()
    val cfg = uiState.settings.cloudConfig
    val cloud = uiState.cloudState
    val ftp = uiState.ftpState
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current

    // 0=WebDAV, 1=SFTP, 2=SMB(NAS), 3=FTP
    var protocolIdx by rememberSaveable {
        mutableIntStateOf(
            when (cfg.protocol) {
                CloudProtocol.WEBDAV -> 0
                CloudProtocol.SFTP -> 1
                CloudProtocol.SMB -> 2
            }
        )
    }
    // 记录最近一次选中的云端协议下标，切往 FTP 的退场动画期间避免闪烁为 SMB。
    var lastCloudProtocolIdx by rememberSaveable { mutableIntStateOf(protocolIdx.coerceIn(0, 2)) }
    LaunchedEffect(protocolIdx) {
        if (protocolIdx in 0..2) {
            lastCloudProtocolIdx = protocolIdx
        }
    }

    val protocolChoices = listOf("WebDAV", "SFTP", "SMB (NAS)", "FTP")

    // 按协议隔离草稿，切换协议芯片时不覆盖已保存的 cloudConfig 与默认端口。
    var draftsByProtocol by remember {
        mutableStateOf(
            CloudProtocol.entries.associateWith { proto ->
                if (proto == cfg.protocol) {
                    CloudProtocolDraft.fromConfig(cfg)
                } else {
                    CloudProtocolDraft(
                        host = cfg.host,
                        port = proto.defaultPort.toString(),
                        username = cfg.username,
                        password = cfg.password,
                        remotePath = cfg.remotePath,
                        useTls = proto == CloudProtocol.WEBDAV
                    )
                }
            }
        )
    }
    LaunchedEffect(cfg) {
        draftsByProtocol = draftsByProtocol.toMutableMap().apply {
            put(cfg.protocol, CloudProtocolDraft.fromConfig(cfg))
        }
    }

    var pwdVisible by remember { mutableStateOf(false) }
    var remoteDownloadName by rememberSaveable { mutableStateOf("") }

    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        protocolChoices.forEachIndexed { idx, label ->
            CartoonChip(
                text = label,
                containerColor = if (protocolIdx == idx) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                onClick = { protocolIdx = idx }
            )
        }
    }

    // 复用同一块远程传输舞台，避免切换协议时重建画布产生闪断。
    TransferBeamCanvas(
        isScanning = false,
        isTransferring = if (protocolIdx == 3) ftp.isTransferring else cloud.isTransferring,
        isReceiving = false,
        isFtpMode = true,
        speedBytesPerSec = if (protocolIdx == 3) ftp.speedBytesPerSec else cloud.speedBytesPerSec,
        modifier = Modifier
            .fillMaxWidth()
            .height(104.dp)
    )

    AnimatedContent(
        targetState = protocolIdx,
        transitionSpec = {
            MotionTokens.directionalHorizontalSlideSpec(
                forward = targetState >= initialState,
                reducedMotion = reducedMotion
            )
        },
        contentKey = { if (it == 3) 3 else 0 },
        label = "remoteProtocolPanel"
    ) { idx ->
        if (idx == 3) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
            }
        } else {
            val effectiveCloudIdx = if (protocolIdx in 0..2) protocolIdx else lastCloudProtocolIdx
            val activeProtocol = CloudProtocol.entries[effectiveCloudIdx.coerceIn(0, 2)]
            val draft = draftsByProtocol[activeProtocol] ?: CloudProtocolDraft.fromConfig(cfg)
            val updateDraft: (CloudProtocolDraft) -> Unit = { updated ->
                draftsByProtocol = draftsByProtocol.toMutableMap().apply {
                    put(activeProtocol, updated)
                }
            }
            val persistCloudDraftIfNeeded: () -> Unit = {
                val targetConfig = draft.toConfig(activeProtocol)
                if (targetConfig != cfg) {
                    onUpdateCloudConfig(targetConfig)
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = CrateColors.CreamCard,
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Column(
                        modifier = Modifier.animateContentSize(
                            animationSpec = if (reducedMotion) {
                                snap()
                            } else {
                                spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            }
                        ),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AnimatedContent(
                                targetState = activeProtocol,
                                transitionSpec = {
                                    MotionTokens.directionalHorizontalSlideSpec(
                                        forward = targetState.ordinal >= initialState.ordinal,
                                        reducedMotion = reducedMotion
                                    )
                                },
                                label = "cloudProtocolTitle"
                            ) { proto ->
                                Text(
                                    text = "${proto.label} 远程服务器配置",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                                )
                            }
                            androidx.compose.animation.AnimatedVisibility(
                                visible = cloud.hasResumeCheckpoint,
                                enter = MotionTokens.badgePopEnter(reducedMotion),
                                exit = MotionTokens.badgePopExit(reducedMotion)
                            ) {
                                CartoonChip(text = "支持断点续传", containerColor = CrateColors.StampGreenLight)
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = draft.host,
                                onValueChange = { updateDraft(draft.copy(host = it)) },
                                label = { Text("服务器地址") },
                                singleLine = true,
                                modifier = Modifier.weight(1.4f),
                                shape = RoundedCornerShape(12.dp)
                            )
                            OutlinedTextField(
                                value = draft.port,
                                onValueChange = { updateDraft(draft.copy(port = it.filter(Char::isDigit))) },
                                label = { Text("端口") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(0.7f),
                                shape = RoundedCornerShape(12.dp)
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = draft.username,
                                onValueChange = { updateDraft(draft.copy(username = it)) },
                                label = { Text("用户名") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            )
                            OutlinedTextField(
                                value = draft.password,
                                onValueChange = { updateDraft(draft.copy(password = it)) },
                                label = { Text("密码") },
                                singleLine = true,
                                visualTransformation = if (pwdVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                trailingIcon = {
                                    IconButton(onClick = { pwdVisible = !pwdVisible }) {
                                        AnimatedContent(
                                            targetState = pwdVisible,
                                            transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                                            label = "cloudPwdVisibility"
                                        ) { visible ->
                                            Icon(
                                                imageVector = if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                                contentDescription = if (visible) "隐藏密码" else "显示密码"
                                            )
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp)
                            )
                        }

                        OutlinedTextField(
                            value = draft.remotePath,
                            onValueChange = { updateDraft(draft.copy(remotePath = it)) },
                            label = {
                                Text(if (activeProtocol == CloudProtocol.SMB) "共享路径（如 /Backup）" else "远程目录")
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        )

                        androidx.compose.animation.AnimatedVisibility(
                            visible = activeProtocol == CloudProtocol.WEBDAV,
                            enter = MotionTokens.expandCollapseEnter(reducedMotion),
                            exit = MotionTokens.expandCollapseExit(reducedMotion)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("启用 HTTPS 安全连接", style = MaterialTheme.typography.titleMedium)
                                Switch(
                                    checked = draft.useTls,
                                    onCheckedChange = { enabled ->
                                        // 仅在当前仍为默认端口（80/443）时自动联动切换，保留用户自定义端口。
                                        val currentPort = draft.port.toIntOrNull() ?: 0
                                        updateDraft(
                                            draft.copy(
                                                useTls = enabled,
                                                port = WebDavEndpoint.togglePortForTls(currentPort, enabled).toString()
                                            )
                                        )
                                    }
                                )
                            }
                        }

                        var retainedCloudTestMessage by remember { mutableStateOf(cloud.lastTestMessage) }
                        var retainedCloudTestSuccess by remember { mutableStateOf(cloud.lastTestSuccess) }
                        LaunchedEffect(cloud.lastTestMessage, cloud.lastTestSuccess) {
                            if (cloud.lastTestMessage.isNotBlank()) {
                                retainedCloudTestMessage = cloud.lastTestMessage
                                retainedCloudTestSuccess = cloud.lastTestSuccess
                            }
                        }
                        androidx.compose.animation.AnimatedVisibility(
                            visible = cloud.lastTestMessage.isNotBlank(),
                            enter = MotionTokens.expandCollapseEnter(reducedMotion),
                            exit = MotionTokens.expandCollapseExit(reducedMotion)
                        ) {
                            val ok = if (cloud.lastTestMessage.isNotBlank()) cloud.lastTestSuccess else retainedCloudTestSuccess
                            val msgColor by animateColorAsState(
                                targetValue = if (ok == true) semantics.onSuccessContainer else scheme.error,
                                animationSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion),
                                label = "cloudTestMsgColor"
                            )
                            Text(
                                text = cloud.lastTestMessage.ifBlank { retainedCloudTestMessage },
                                style = MaterialTheme.typography.labelMedium,
                                color = msgColor
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            CartoonButton(
                                text = "保存配置",
                                leadingIcon = Icons.Rounded.Save,
                                containerColor = CrateColors.KraftPaperSurface,
                                modifier = Modifier.weight(1f),
                                onClick = { onUpdateCloudConfig(draft.toConfig(activeProtocol)) }
                            )
                            CartoonButton(
                                text = if (cloud.isTesting) "测试中..." else "测试连接",
                                leadingIcon = Icons.Rounded.Verified,
                                enabled = !cloud.isTesting && draft.host.isNotBlank(),
                                containerColor = CrateColors.TapeAmber,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    persistCloudDraftIfNeeded()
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
                            enabled = !cloud.isTransferring && confirmedArchives.isNotEmpty() && draft.host.isNotBlank(),
                            containerColor = CrateColors.TapeAmber,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                // 上传前同步落盘当前协议草稿，与“测试连接”行为保持一致。
                                persistCloudDraftIfNeeded()
                                onUploadArchivesToCloud(confirmedArchives)
                            }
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
                            enabled = !cloud.isTransferring && remoteDownloadName.isNotBlank() && draft.host.isNotBlank(),
                            containerColor = CrateColors.KraftPaperSurface,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                persistCloudDraftIfNeeded()
                                onDownloadFromCloud(remoteDownloadName.trim())
                            }
                        )
                        AnimatedTransferProgressSection(
                            visible = cloud.isTransferring || cloud.statusMessage.isNotBlank(),
                            progressFraction = cloud.progressFraction,
                            bytesTransferred = cloud.bytesTransferred,
                            totalBytes = cloud.totalBytes,
                            speedBytesPerSec = cloud.speedBytesPerSec,
                            statusMessage = cloud.statusMessage,
                            reducedMotion = reducedMotion
                        )
                    }
                }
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
    val reducedMotion = rememberReducedMotionEnabled()

    var host by remember(cfg.host) { mutableStateOf(cfg.host) }
    var port by remember(cfg.port) { mutableStateOf(cfg.port.toString()) }
    var username by remember(cfg.username) { mutableStateOf(cfg.username) }
    var password by remember(cfg.password) { mutableStateOf(cfg.password) }
    var remoteDir by remember(cfg.remoteDir) { mutableStateOf(cfg.remoteDir) }
    var autoUpload by remember(cfg.autoUploadAfterBackup) { mutableStateOf(cfg.autoUploadAfterBackup) }
    var pwdVisible by remember { mutableStateOf(false) }
    var remoteDownloadName by rememberSaveable { mutableStateOf("") }

    val buildFtpConfig: () -> FtpConfig = {
        FtpConfig(
            host = host.trim(),
            port = port.toIntOrNull() ?: 21,
            username = username.trim(),
            password = password,
            remoteDir = remoteDir.trim().ifBlank { "/CrateBackup" },
            autoUploadAfterBackup = autoUpload
        )
    }
    val persistFtpDraftIfNeeded: () -> Unit = {
        val targetConfig = buildFtpConfig()
        if (targetConfig != cfg) {
            onUpdateFtpConfig(targetConfig)
        }
    }

    // 1. FTP 服务器配置卡片（远程传输动画舞台已由外层容器共享挂载）。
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
                            AnimatedContent(
                                targetState = pwdVisible,
                                transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                                label = "ftpPwdVisibility"
                            ) { visible ->
                                Icon(
                                    imageVector = if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (visible) "隐藏密码" else "显示密码"
                                )
                            }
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
                            buildFtpConfig().copy(autoUploadAfterBackup = checked)
                        )
                    }
                )
            }

            var retainedFtpTestMessage by remember { mutableStateOf(ftp.lastTestMessage) }
            var retainedFtpTestSuccess by remember { mutableStateOf(ftp.lastTestSuccess) }
            LaunchedEffect(ftp.lastTestMessage, ftp.lastTestSuccess) {
                if (ftp.lastTestMessage.isNotBlank()) {
                    retainedFtpTestMessage = ftp.lastTestMessage
                    retainedFtpTestSuccess = ftp.lastTestSuccess
                }
            }
            AnimatedVisibility(
                visible = ftp.lastTestMessage.isNotBlank(),
                enter = MotionTokens.expandCollapseEnter(reducedMotion),
                exit = MotionTokens.expandCollapseExit(reducedMotion)
            ) {
                val ok = if (ftp.lastTestMessage.isNotBlank()) ftp.lastTestSuccess else retainedFtpTestSuccess
                val msgColor by animateColorAsState(
                    targetValue = if (ok == true) semantics.onSuccessContainer else scheme.error,
                    animationSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion),
                    label = "ftpTestMsgColor"
                )
                Text(
                    text = ftp.lastTestMessage.ifBlank { retainedFtpTestMessage },
                    style = MaterialTheme.typography.labelMedium,
                    color = msgColor
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CartoonButton(
                    text = "保存配置",
                    leadingIcon = Icons.Rounded.Save,
                    containerColor = CrateColors.KraftPaperSurface,
                    modifier = Modifier.weight(1f),
                    onClick = { onUpdateFtpConfig(buildFtpConfig()) }
                )
                CartoonButton(
                    text = if (ftp.isTesting) "测试中..." else "测试连接",
                    leadingIcon = Icons.Rounded.Verified,
                    enabled = !ftp.isTesting && host.isNotBlank(),
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        persistFtpDraftIfNeeded()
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
                onClick = {
                    // 上传前同步落盘当前 FTP 草稿，与“测试连接”行为保持一致。
                    persistFtpDraftIfNeeded()
                    onUploadArchivesToFtp(confirmedArchives)
                }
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
                onClick = {
                    persistFtpDraftIfNeeded()
                    onDownloadFromFtp(remoteDownloadName.trim())
                }
            )

            AnimatedTransferProgressSection(
                visible = ftp.isTransferring || ftp.statusMessage.isNotBlank(),
                progressFraction = ftp.progressFraction,
                bytesTransferred = ftp.bytesTransferred,
                totalBytes = ftp.totalBytes,
                speedBytesPerSec = ftp.speedBytesPerSec,
                statusMessage = ftp.statusMessage,
                reducedMotion = reducedMotion
            )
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
 * 带折叠进退场动画的传输进度区域封装，收起期间保留上一条状态文案以避免高度瞬时塌缩闪白。
 *
 * @param visible 是否展示进度区域。
 * @param progressFraction 归一化进度（0..1）。
 * @param bytesTransferred 已传输字节数。
 * @param totalBytes 总字节数。
 * @param speedBytesPerSec 实时或平滑传输速率（字节/秒）。
 * @param statusMessage 当前传输状态说明文本。
 * @param reducedMotion 是否启用减弱动效。
 */
@Composable
private fun AnimatedTransferProgressSection(
    visible: Boolean,
    progressFraction: Float,
    bytesTransferred: Long,
    totalBytes: Long,
    speedBytesPerSec: Long,
    statusMessage: String,
    reducedMotion: Boolean
) {
    var retainedMessage by remember { mutableStateOf(statusMessage) }
    LaunchedEffect(statusMessage, visible) {
        if (visible) {
            retainedMessage = statusMessage
        }
    }
    AnimatedVisibility(
        visible = visible,
        enter = MotionTokens.expandCollapseEnter(reducedMotion),
        exit = MotionTokens.expandCollapseExit(reducedMotion)
    ) {
        TransferProgressBox(
            progressFraction = progressFraction,
            bytesTransferred = bytesTransferred,
            totalBytes = totalBytes,
            speedBytesPerSec = speedBytesPerSec,
            statusMessage = if (visible) statusMessage else retainedMessage
        )
    }
}

/**
 * 通用实时传输速率与平滑进度条展示块（LAN / Cloud / FTP 复用）。
 *
 * @param progressFraction 归一化进度（0..1）。
 * @param bytesTransferred 已传输字节数。
 * @param totalBytes 总字节数。
 * @param speedBytesPerSec 实时传输速率（字节/秒）。
 * @param statusMessage 状态或错误说明文本。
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
    val reducedMotion = rememberReducedMotionEnabled()
    val animatedProgress by animateFloatAsState(
        targetValue = progressFraction.coerceIn(0f, 1f),
        animationSpec = MotionTokens.floatSpec(
            durationMillis = MotionTokens.DURATION_STANDARD,
            reducedMotion = reducedMotion
        ),
        label = "transferProgressBar"
    )
    var retainedStatus by remember { mutableStateOf(statusMessage) }
    LaunchedEffect(statusMessage) {
        if (statusMessage.isNotBlank()) {
            retainedStatus = statusMessage
        }
    }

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
            progress = { animatedProgress },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
        )
        AnimatedVisibility(
            visible = statusMessage.isNotBlank(),
            enter = MotionTokens.expandCollapseEnter(reducedMotion),
            exit = MotionTokens.expandCollapseExit(reducedMotion)
        ) {
            val activeMessage = statusMessage.ifBlank { retainedStatus }
            val isFailure = activeMessage.contains("失败") ||
                activeMessage.contains("拦截") ||
                activeMessage.contains("超时") ||
                activeMessage.contains("拒绝") ||
                activeMessage.contains("无法") ||
                activeMessage.contains("中断") ||
                activeMessage.contains("未授予")
            val statusColor by animateColorAsState(
                targetValue = if (isFailure) scheme.error else scheme.onSurfaceVariant,
                animationSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion),
                label = "transferStatusColor"
            )
            Text(
                text = activeMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = statusColor
            )
        }
    }
}
