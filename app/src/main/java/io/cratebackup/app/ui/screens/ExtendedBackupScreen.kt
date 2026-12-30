package io.cratebackup.app.ui.screens

import android.Manifest
import android.content.Intent
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Photo
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import io.cratebackup.app.data.ExtendedDataSourceStore
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.ExtendedDataEstimate
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.MediaFolderBucket
import io.cratebackup.app.domain.MediaKind
import io.cratebackup.app.extended.ExtendedDataBackupService
import io.cratebackup.app.extended.ExtendedFileOperations
import io.cratebackup.app.extended.UserFileBackup
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.PassphraseDialog
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import io.cratebackup.app.viewmodel.CrateBackupUiState
import kotlinx.coroutines.launch

/** 扩展数据选择页诊断日志标签（仅记录分类标识与异常类型，不输出配置内容或文件路径）。 */
private const val TAG = "ExtendedBackupScreen"

/**
 * 备份流程第 2 步：选择扩展数据（可选），与应用统一打包进同一个备份批次。
 *
 * 功能要点：
 * 1. 异步估算全部扩展数据类型的条目数与预计体积，并在每张卡片及底部汇总栏实时展示；
 * 2. 将相册拆分为独立的「相册照片」([ExtendedDataType.PHOTOS]) 与「相册视频」([ExtendedDataType.VIDEOS]) 两张卡片；
 * 3. 照片与视频卡片支持展开下拉文件夹列表，展示每个文件夹的文件数与预计大小，支持按文件夹勾选/取消勾选，
 *    变更后立即持久化至 [ExtendedDataSourceStore] 并实时重算该卡片与底部总预计大小；
 * 4. 适配全部四态主题（卡通纸箱工坊浅/深色、Material Design 3 浅/深色），采用 `LazyColumn` 保证长列表流畅滑动。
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
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val reducedMotion = rememberReducedMotionEnabled()
    val extendedService = remember(context) { ExtendedDataBackupService(context.applicationContext) }

    var showPassphrasePrompt by remember { mutableStateOf(false) }
    var pendingToggleAfterPerm by rememberSaveable { mutableStateOf<ExtendedDataType?>(null) }
    var pendingFolderType by rememberSaveable { mutableStateOf<ExtendedDataType?>(null) }
    var notesFolderName by remember {
        mutableStateOf(ExtendedDataSourceStore.displayName(context, ExtendedDataType.NOTES).orEmpty())
    }
    var recordingsFolderName by remember {
        mutableStateOf(ExtendedDataSourceStore.displayName(context, ExtendedDataType.RECORDINGS).orEmpty())
    }
    var showUserFilePicker by rememberSaveable { mutableStateOf(false) }
    var userFileSelections by remember { mutableStateOf(UserFileBackup.selections(context)) }

    // 异步预计大小与相册文件夹扫描状态
    var estimates by remember { mutableStateOf<Map<ExtendedDataType, ExtendedDataEstimate>>(emptyMap()) }
    var isEstimating by remember { mutableStateOf(true) }

    // 相册照片与视频的已排除文件夹集合；读取 JSON 损坏时保持 null（锁定状态），严禁静默回退为空集。
    var excludedPhotoFolders by remember {
        mutableStateOf(loadExcludedMediaFoldersOrNull(context, MediaKind.PHOTOS))
    }
    var excludedVideoFolders by remember {
        mutableStateOf(loadExcludedMediaFoldersOrNull(context, MediaKind.VIDEOS))
    }
    var pendingResetCorruptKind by rememberSaveable { mutableStateOf<MediaKind?>(null) }

    // 照片与视频文件夹下拉列表的展开状态
    var photosExpanded by rememberSaveable { mutableStateOf(false) }
    var videosExpanded by rememberSaveable { mutableStateOf(false) }

    val selectableTypes = remember { ExtendedDataType.selectableEntries }
    val useRootMediaBypass = uiState.rootAvailable || uiState.settings.mode == BackupMode.ROOT

    /**
     * 刷新单项扩展数据的异步预计大小与媒体文件夹列表。
     *
     * @param type 需要重新统计的扩展数据类型。
     */
    fun refreshEstimateFor(type: ExtendedDataType) {
        coroutineScope.launch {
            val updated = extendedService.estimateSingleExtendedData(
                type = type,
                rootAvailable = useRootMediaBypass
            )
            estimates = estimates + (type to updated)
        }
    }

    /**
     * 在 Root 模式下静默授予媒体读取权限并在成功后更新勾选状态与文件夹列表，
     * 全程不调用 `permissionLauncher`，避免触发系统「媒体选择工具」。
     *
     * @param type 目标相册媒体类型。
     * @param toggleCardIfUnchecked 授权成功后是否自动勾选卡片。
     * @param expandDropdown 授权成功后是否自动展开文件夹下拉列表。
     */
    fun handleRootSilentMediaGrant(
        type: ExtendedDataType,
        toggleCardIfUnchecked: Boolean,
        expandDropdown: Boolean
    ) {
        coroutineScope.launch {
            val granted = extendedService.ensureMediaPermissionsIfRoot(rootAvailable = true)
            val readable = granted || extendedService.hasPermissionFor(type, forWrite = false)
            if (readable) {
                if (toggleCardIfUnchecked && type !in uiState.selectedExtendedTypes) {
                    onToggleExtendedType(type)
                }
                refreshEstimateFor(type)
                if (expandDropdown) {
                    if (type == ExtendedDataType.PHOTOS) photosExpanded = true
                    if (type == ExtendedDataType.VIDEOS) videosExpanded = true
                }
            } else {
                Toast.makeText(
                    context,
                    "Root 静默授予${type.label}权限失败，请检查 Root 授权状态",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    // 进入页面或 Root 状态变化时并行异步估算全部扩展数据类型（Root 模式自动静默授权媒体读取）
    LaunchedEffect(useRootMediaBypass) {
        isEstimating = true
        estimates = extendedService.estimateAllExtendedData(
            rootAvailable = useRootMediaBypass,
            types = selectableTypes
        )
        isEstimating = false
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grantMap ->
        val target = pendingToggleAfterPerm
        pendingToggleAfterPerm = null
        val granted = when (target) {
            ExtendedDataType.CONTACTS -> grantMap[Manifest.permission.READ_CONTACTS] == true
            ExtendedDataType.SMS -> grantMap[Manifest.permission.READ_SMS] == true
            ExtendedDataType.CALL_LOGS -> grantMap[Manifest.permission.READ_CALL_LOG] == true
            ExtendedDataType.PHOTOS -> isMediaPermissionGranted(grantMap, MediaKind.PHOTOS)
            ExtendedDataType.VIDEOS -> isMediaPermissionGranted(grantMap, MediaKind.VIDEOS)
            else -> grantMap.values.any { value -> value }
        }
        if (target != null && granted) {
            if (target !in uiState.selectedExtendedTypes) {
                onToggleExtendedType(target)
            }
            // 授权成功后立即触发该项重新统计与相册文件夹扫描，并自动展开文件夹下拉列表方便细选
            refreshEstimateFor(target)
            if (target == ExtendedDataType.PHOTOS) photosExpanded = true
            if (target == ExtendedDataType.VIDEOS) videosExpanded = true
        } else if (target != null) {
            Toast.makeText(context, "未授予读取权限，无法加入${target.label}备份", Toast.LENGTH_SHORT).show()
        }
    }

    /** 接收笔记或录音来源目录授权并持久化目录名称。 */
    val directoryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val target = pendingFolderType
        pendingFolderType = null
        if (uri != null && target != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val folder = DocumentFile.fromTreeUri(context, uri)
                    ?: error("无法打开所选文件夹")
                check(folder.isDirectory && folder.canRead()) { "无法读取所选文件夹" }
                val name = folder.name ?: error("无法读取所选文件夹名称")
                ExtendedDataSourceStore.save(context, target, uri, name)
                name
            }.onSuccess { name ->
                when (target) {
                    ExtendedDataType.NOTES -> notesFolderName = name
                    ExtendedDataType.RECORDINGS -> recordingsFolderName = name
                    else -> Unit
                }
                if (target !in uiState.selectedExtendedTypes) onToggleExtendedType(target)
                refreshEstimateFor(target)
            }.onFailure {
                Toast.makeText(context, "无法访问所选文件夹，请重新选择并授予读取权限", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * 拉起系统 SAF 目录选择器以指定笔记或录音来源文件夹。
     *
     * @param type 目标类型（[ExtendedDataType.NOTES] 或 [ExtendedDataType.RECORDINGS]）。
     */
    fun selectSourceFolder(type: ExtendedDataType) {
        pendingFolderType = type
        directoryPicker.launch(null)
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

    if (showUserFilePicker) {
        UserFileBackupPicker(
            initialSelections = userFileSelections,
            rootAvailable = uiState.rootAvailable,
            onDismiss = { showUserFilePicker = false },
            onConfirm = { selections ->
                UserFileBackup.saveSelections(context, selections)
                userFileSelections = selections
                showUserFilePicker = false
                if ((ExtendedDataType.FILES in uiState.selectedExtendedTypes) != selections.isNotEmpty()) {
                    onToggleExtendedType(ExtendedDataType.FILES)
                }
                refreshEstimateFor(ExtendedDataType.FILES)
            }
        )
    }

    val resetKind = pendingResetCorruptKind
    if (resetKind != null) {
        val targetType = if (resetKind == MediaKind.PHOTOS) ExtendedDataType.PHOTOS else ExtendedDataType.VIDEOS
        val scannedFolders = estimates[targetType]?.mediaFolders.orEmpty()
        AlertDialog(
            onDismissRequest = { pendingResetCorruptKind = null },
            title = { Text("重置${resetKind.label}排除配置") },
            text = {
                Text(
                    text = if (scannedFolders.isNotEmpty()) {
                        "检测到${resetKind.label}已排除文件夹配置已损坏，原记录已保留至备份键。" +
                            "重置后将默认取消勾选当前全部 ${scannedFolders.size} 个文件夹，避免误备份隐私目录；请在展开列表中手动重新勾选。"
                    } else {
                        "检测到${resetKind.label}已排除文件夹配置已损坏，原记录已保留至备份键。" +
                            "当前尚未扫描到文件夹列表，确认重置将清空损坏记录并恢复默认状态，请在扫描完成后立即核对勾选范围。"
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val safeDefault = scannedFolders
                            .map { ExtendedFileOperations.normalizeRelativeFolderPath(it.relativePath) }
                            .toSet()
                        ExtendedDataSourceStore.setExcludedMediaFolders(context, resetKind, safeDefault)
                        when (resetKind) {
                            MediaKind.PHOTOS -> {
                                excludedPhotoFolders = safeDefault
                                if (safeDefault.isNotEmpty()) photosExpanded = true
                            }

                            MediaKind.VIDEOS -> {
                                excludedVideoFolders = safeDefault
                                if (safeDefault.isNotEmpty()) videosExpanded = true
                            }
                        }
                        pendingResetCorruptKind = null
                        val tip = if (safeDefault.isNotEmpty()) {
                            "已重置并默认排除全部${resetKind.label}文件夹，请手动勾选需要备份的目录"
                        } else {
                            "已清空损坏的${resetKind.label}排除配置，请在扫描完成后核对文件夹勾选"
                        }
                        Toast.makeText(context, tip, Toast.LENGTH_LONG).show()
                    }
                ) {
                    Text(if (scannedFolders.isNotEmpty()) "重置并默认排除" else "确认重置")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingResetCorruptKind = null }) {
                    Text("取消")
                }
            }
        )
    }

    val selectedAppCount = uiState.selectedPackages.size
    val selectedExtCount = uiState.selectedExtendedTypes.size
    val hasSelectedCorruptMedia =
        (ExtendedDataType.PHOTOS in uiState.selectedExtendedTypes && excludedPhotoFolders == null) ||
            (ExtendedDataType.VIDEOS in uiState.selectedExtendedTypes && excludedVideoFolders == null)
    val canStartBackup = (selectedAppCount > 0 || selectedExtCount > 0) && !hasSelectedCorruptMedia

    // 动态计算已勾选扩展数据的总预计体积（相册照片/视频严格按当前已勾选文件夹实时汇总）
    val selectedExtendedEstimatedBytes = remember(
        uiState.selectedExtendedTypes,
        estimates,
        excludedPhotoFolders,
        excludedVideoFolders
    ) {
        uiState.selectedExtendedTypes.sumOf { type ->
            val estimate = estimates[type] ?: return@sumOf 0L
            computeEffectiveEstimateBytes(
                type = type,
                estimate = estimate,
                excludedPhotoFolders = excludedPhotoFolders,
                excludedVideoFolders = excludedVideoFolders
            )
        }
    }

    // 按单应用的本体/数据勾选范围汇总预计体积，与第 1 步 AppSelectionScreen 保持口径一致。
    val selectedAppsEstimatedBytes = remember(
        uiState.apps,
        uiState.selectedPackages,
        uiState.appBackupScopes,
        uiState.settings.mode
    ) {
        if (uiState.selectedPackages.isEmpty()) 0L
        else {
            var total = 0L
            for (app in uiState.apps) {
                if (app.appKey in uiState.selectedPackages) {
                    val scope = uiState.scopeFor(app.appKey)
                    if (scope.includeApk) total += app.apkSizeBytes.coerceAtLeast(0L)
                    if (scope.includeData && app.dataSizeBytes > 0L) total += app.dataSizeBytes
                }
            }
            total
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background)
            .statusBarsPadding()
    ) {
        // 顶部栏：返回 + 标题 + 已选应用胶囊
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
                    text = "将与所选应用打包在同一次备份批次中，支持相册分文件夹细选",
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

        // 扩展数据勾选清单（使用 LazyColumn 保持长列表与展开文件夹时的流畅帧率）
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(
                items = selectableTypes,
                key = { it.name },
                contentType = { if (it.isMediaType) "media_card" else "standard_card" }
            ) { type ->
                val checked = type in uiState.selectedExtendedTypes
                val estimate = estimates[type]
                val mediaKind = MediaKind.fromExtendedDataType(type)
                val selectedSourceFolder = when (type) {
                    ExtendedDataType.NOTES -> notesFolderName
                    ExtendedDataType.RECORDINGS -> recordingsFolderName
                    ExtendedDataType.FILES -> when (userFileSelections.size) {
                        0 -> ""
                        1 -> userFileSelections.single().name
                        else -> "${userFileSelections.size} 个目录"
                    }
                    else -> ""
                }
                val excludedSet = when (mediaKind) {
                    MediaKind.PHOTOS -> excludedPhotoFolders
                    MediaKind.VIDEOS -> excludedVideoFolders
                    null -> emptySet()
                }
                val isExclusionCorrupt = mediaKind != null && excludedSet == null
                val isExpanded = when (mediaKind) {
                    MediaKind.PHOTOS -> photosExpanded && !isExclusionCorrupt
                    MediaKind.VIDEOS -> videosExpanded && !isExclusionCorrupt
                    null -> false
                }

                ExtendedDataTypeCard(
                    type = type,
                    checked = checked,
                    rootAvailable = uiState.rootAvailable,
                    isEstimating = isEstimating && estimate == null,
                    estimate = estimate,
                    selectedSourceFolder = selectedSourceFolder,
                    excludedMediaFolders = excludedSet.orEmpty(),
                    mediaExclusionCorrupt = isExclusionCorrupt,
                    isFolderDropdownExpanded = isExpanded,
                    reducedMotion = reducedMotion,
                    onToggleCard = {
                        if (checked) {
                            onToggleExtendedType(type)
                        } else if (isExclusionCorrupt) {
                            Toast.makeText(
                                context,
                                "${type.label}排除文件夹配置已损坏，请先重置后再勾选",
                                Toast.LENGTH_LONG
                            ).show()
                        } else if (type == ExtendedDataType.FILES && userFileSelections.isEmpty()) {
                            showUserFilePicker = true
                        } else if (type == ExtendedDataType.NOTES || type == ExtendedDataType.RECORDINGS) {
                            if (selectedSourceFolder.isBlank()) {
                                selectSourceFolder(type)
                            } else {
                                onToggleExtendedType(type)
                            }
                        } else if (type.isMediaType && useRootMediaBypass) {
                            if (!extendedService.hasPermissionFor(type, forWrite = false)) {
                                handleRootSilentMediaGrant(
                                    type = type,
                                    toggleCardIfUnchecked = true,
                                    expandDropdown = true
                                )
                            } else {
                                onToggleExtendedType(type)
                            }
                        } else {
                            val perms = permissionsFor(type)
                            if (perms.isNotEmpty() && !extendedService.hasPermissionFor(type, forWrite = false)) {
                                pendingToggleAfterPerm = type
                                permissionLauncher.launch(perms)
                            } else {
                                onToggleExtendedType(type)
                            }
                        }
                    },
                    onSelectSourceFolder = {
                        if (type == ExtendedDataType.FILES) showUserFilePicker = true
                        else selectSourceFolder(type)
                    },
                    onToggleFolderDropdown = {
                        if (isExclusionCorrupt) {
                            pendingResetCorruptKind = mediaKind
                            return@ExtendedDataTypeCard
                        }
                        when (mediaKind) {
                            MediaKind.PHOTOS -> {
                                if (estimate?.permissionRequired == true) {
                                    if (useRootMediaBypass) {
                                        handleRootSilentMediaGrant(
                                            type = type,
                                            toggleCardIfUnchecked = false,
                                            expandDropdown = true
                                        )
                                    } else {
                                        pendingToggleAfterPerm = type
                                        permissionLauncher.launch(permissionsFor(type))
                                    }
                                } else {
                                    photosExpanded = !photosExpanded
                                }
                            }

                            MediaKind.VIDEOS -> {
                                if (estimate?.permissionRequired == true) {
                                    if (useRootMediaBypass) {
                                        handleRootSilentMediaGrant(
                                            type = type,
                                            toggleCardIfUnchecked = false,
                                            expandDropdown = true
                                        )
                                    } else {
                                        pendingToggleAfterPerm = type
                                        permissionLauncher.launch(permissionsFor(type))
                                    }
                                } else {
                                    videosExpanded = !videosExpanded
                                }
                            }

                            null -> Unit
                        }
                    },
                    onToggleMediaFolder = { folder ->
                        if (mediaKind != null) {
                            val updated = try {
                                ExtendedDataSourceStore.toggleMediaFolderSelection(
                                    context = context,
                                    kind = mediaKind,
                                    folderRelativePath = folder.relativePath
                                )
                            } catch (error: IllegalStateException) {
                                Log.w(
                                    TAG,
                                    "切换相册排除文件夹失败，已锁定分类: kind=${mediaKind.archiveSubDir}, cause=${error.javaClass.simpleName}"
                                )
                                null
                            }
                            when (mediaKind) {
                                MediaKind.PHOTOS -> {
                                    excludedPhotoFolders = updated
                                    if (updated == null) photosExpanded = false
                                }

                                MediaKind.VIDEOS -> {
                                    excludedVideoFolders = updated
                                    if (updated == null) videosExpanded = false
                                }
                            }
                            if (updated == null) {
                                Toast.makeText(
                                    context,
                                    "${mediaKind.label}排除配置已损坏，已锁定以防误备份隐私目录",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    },
                    onResetCorruptMediaExclusion = {
                        if (mediaKind != null) {
                            pendingResetCorruptKind = mediaKind
                        }
                    },
                    onSelectAllMediaFolders = {
                        if (mediaKind != null && !isExclusionCorrupt) {
                            ExtendedDataSourceStore.setExcludedMediaFolders(context, mediaKind, emptySet())
                            when (mediaKind) {
                                MediaKind.PHOTOS -> excludedPhotoFolders = emptySet()
                                MediaKind.VIDEOS -> excludedVideoFolders = emptySet()
                            }
                        }
                    },
                    onClearAllMediaFolders = {
                        if (mediaKind != null && estimate != null && !isExclusionCorrupt) {
                            val allPaths = estimate.mediaFolders
                                .map { ExtendedFileOperations.normalizeRelativeFolderPath(it.relativePath) }
                                .toSet()
                            ExtendedDataSourceStore.setExcludedMediaFolders(context, mediaKind, allPaths)
                            when (mediaKind) {
                                MediaKind.PHOTOS -> excludedPhotoFolders = allPaths
                                MediaKind.VIDEOS -> excludedVideoFolders = allPaths
                            }
                        }
                    }
                )
            }
        }

        // 底部常驻汇总条（展示已选项数、预计扩展大小与总大小）及「开始打包」主行动按钮
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(scheme.surfaceContainer)
                .then(if (isMd3) Modifier else Modifier.border(1.5.dp, semantics.borderColor))
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val totalEstimatedBytes = selectedAppsEstimatedBytes + selectedExtendedEstimatedBytes
                val extChipEstimating = isEstimating && selectedExtCount > 0
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AnimatedContent(
                        targetState = selectedAppCount to selectedExtCount,
                        transitionSpec = {
                            MotionTokens.metricTickerSpec(
                                forward = (targetState.first + targetState.second) >=
                                    (initialState.first + initialState.second),
                                reducedMotion = reducedMotion
                            )
                        },
                        label = "extSummaryCount"
                    ) { (appCount, extCount) ->
                        Text(
                            text = "已选 $appCount 个应用 + $extCount 项扩展数据",
                            style = MaterialTheme.typography.titleMedium.copy(
                                color = scheme.onSurface,
                                fontWeight = FontWeight.ExtraBold
                            )
                        )
                    }
                    AnimatedContent(
                        targetState = if (extChipEstimating) "估算中..." else "扩展 ${formatBytes(selectedExtendedEstimatedBytes)}",
                        transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                        label = "extEstimateChip"
                    ) { chipText ->
                        CartoonChip(
                            text = chipText,
                            containerColor = CrateColors.KraftPaperSurface
                        )
                    }
                }
                AnimatedVisibility(
                    visible = canStartBackup,
                    enter = MotionTokens.expandCollapseEnter(reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion)
                ) {
                    val totalSummaryText = when {
                        selectedAppCount > 0 && selectedExtCount > 0 ->
                            "预计总大小 ${formatBytes(totalEstimatedBytes)}（应用 ${formatBytes(selectedAppsEstimatedBytes)} + 扩展 ${formatBytes(selectedExtendedEstimatedBytes)}）"
                        selectedExtCount > 0 ->
                            "预计备份大小 ${formatBytes(selectedExtendedEstimatedBytes)}"
                        else ->
                            "预计备份大小 ${formatBytes(selectedAppsEstimatedBytes)}"
                    }
                    AnimatedContent(
                        targetState = totalSummaryText,
                        transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                        label = "extTotalSummaryText"
                    ) { summary ->
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.labelMedium,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
                CartoonButton(
                    text = when {
                        hasSelectedCorruptMedia -> "请先重置或取消勾选已损坏的相册项"
                        canStartBackup -> "开始打包 (${selectedAppCount + selectedExtCount} 项)"
                        else -> "请至少选择 1 个应用或 1 项扩展数据"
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

/**
 * 单项扩展数据选择卡片，展示图标、描述、实时预计大小与条目数；
 * 当类型为 [ExtendedDataType.PHOTOS] 或 [ExtendedDataType.VIDEOS] 时内置可展开的文件夹多选下拉列表。
 *
 * @param type 扩展数据类型。
 * @param checked 当前卡片是否已勾选加入本次备份。
 * @param rootAvailable 设备是否具备可用 Root 权限。
 * @param isEstimating 是否正在异步估算本项大小。
 * @param estimate 异步估算结果（未完成时为 `null`）。
 * @param selectedSourceFolder 笔记、录音、文件来源名或相册媒体统计用 SAF 目录名。
 * @param excludedMediaFolders 相册类卡片当前被取消勾选的文件夹相对路径集合。
 * @param mediaExclusionCorrupt 相册类卡片持久化排除集是否损坏（为 `true` 时锁定卡片并禁止展开勾选）。
 * @param isFolderDropdownExpanded 相册文件夹下拉列表是否处于展开状态。
 * @param reducedMotion 是否启用减弱动效。
 * @param onToggleCard 切换卡片勾选状态回调。
 * @param onSelectSourceFolder 选择或更换用户文件、笔记/录音来源或相册媒体统计目录回调。
 * @param onToggleFolderDropdown 展开或收起相册文件夹下拉列表回调。
 * @param onToggleMediaFolder 切换单个相册文件夹勾选状态回调。
 * @param onResetCorruptMediaExclusion 点击检查并重置已损坏排除配置回调。
 * @param onSelectAllMediaFolders 一键全选所有相册文件夹回调。
 * @param onClearAllMediaFolders 一键取消勾选所有相册文件夹回调。
 */
@Composable
private fun ExtendedDataTypeCard(
    type: ExtendedDataType,
    checked: Boolean,
    rootAvailable: Boolean,
    isEstimating: Boolean,
    estimate: ExtendedDataEstimate?,
    selectedSourceFolder: String,
    excludedMediaFolders: Set<String>,
    mediaExclusionCorrupt: Boolean,
    isFolderDropdownExpanded: Boolean,
    reducedMotion: Boolean,
    onToggleCard: () -> Unit,
    onSelectSourceFolder: () -> Unit,
    onToggleFolderDropdown: () -> Unit,
    onToggleMediaFolder: (MediaFolderBucket) -> Unit,
    onResetCorruptMediaExclusion: () -> Unit,
    onSelectAllMediaFolders: () -> Unit,
    onClearAllMediaFolders: () -> Unit
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val mediaKind = MediaKind.fromExtendedDataType(type)

    // 计算当前卡片实际生效的条目数与预计字节数（排除配置损坏时强制显示锁定警示）。
    val effectiveStats = remember(type, estimate, excludedMediaFolders, mediaExclusionCorrupt) {
        if (mediaExclusionCorrupt) {
            EffectiveCardStats(
                badgeText = "排除配置损坏，已锁定以防误备份隐私目录",
                selectedFolderCount = 0,
                isWarning = true
            )
        } else {
            computeEffectiveCardStats(type, estimate, excludedMediaFolders)
        }
    }

    val colorSpec = MotionTokens.colorSpec(
        durationMillis = MotionTokens.DURATION_STANDARD,
        reducedMotion = reducedMotion
    )
    // 使用不透明插值色避免 CartoonCard 硬投影从半透明底板透出，同时绕开 resolveAdaptiveSurfaceColor 对中间透明度帧的跳变映射。
    val targetCardBg = when {
        mediaExclusionCorrupt -> lerp(scheme.surfaceContainerLow, scheme.errorContainer, if (isMd3) 0.42f else 0.34f)
        checked -> lerp(scheme.surfaceContainerLow, scheme.primaryContainer, if (isMd3) 0.52f else 0.42f)
        else -> scheme.surfaceContainerLow
    }
    val cardBg by animateColorAsState(
        targetValue = targetCardBg,
        animationSpec = colorSpec,
        label = "extCardBg"
    )
    val cardBorder by animateColorAsState(
        targetValue = when {
            mediaExclusionCorrupt -> scheme.error.copy(alpha = if (isMd3) 0.72f else 1f)
            isMd3 && checked -> scheme.primary.copy(alpha = 0.6f)
            isMd3 -> Color.Transparent
            checked -> scheme.primary
            else -> semantics.borderColor
        },
        animationSpec = colorSpec,
        label = "extCardBorder"
    )
    val checkTint by animateColorAsState(
        targetValue = when {
            mediaExclusionCorrupt && !checked -> scheme.error.copy(alpha = 0.65f)
            checked -> scheme.primary
            else -> scheme.outline
        },
        animationSpec = colorSpec,
        label = "extCardCheckTint"
    )
    val arrowRotation by animateFloatAsState(
        targetValue = if (isFolderDropdownExpanded) 180f else 0f,
        animationSpec = MotionTokens.floatSpec(MotionTokens.DURATION_STANDARD, reducedMotion),
        label = "extFolderArrowRotation"
    )

    val cardContent: @Composable () -> Unit = {
        Column(modifier = Modifier.fillMaxWidth()) {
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
                        imageVector = iconForExtendedType(type),
                        contentDescription = null,
                        tint = scheme.primary
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = type.label,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                                color = scheme.onSurface
                            )
                            if (type.requiresRoot) {
                                CartoonChip(
                                    text = if (rootAvailable) "需 Root · 可用" else "需 Root",
                                    containerColor = if (rootAvailable) {
                                        CrateColors.StampGreenLight
                                    } else {
                                        CrateColors.KraftPaperDeep
                                    }
                                )
                            }
                        }
                        Text(
                            text = descriptionForExtendedType(type),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant
                        )
                        // 预计大小与数量胶囊行（估算中/完成状态平滑淡入切换）
                        AnimatedContent(
                            targetState = isEstimating,
                            transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                            label = "extEstimateState"
                        ) { estimating ->
                            if (estimating) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(12.dp),
                                        strokeWidth = 1.8.dp
                                    )
                                    Text(
                                        text = "正在估算大小...",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = scheme.onSurfaceVariant
                                    )
                                }
                            } else {
                                Text(
                                    text = effectiveStats.badgeText,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                    color = if (effectiveStats.isWarning) scheme.error else scheme.primary
                                )
                            }
                        }

                        if (type == ExtendedDataType.NOTES || type == ExtendedDataType.RECORDINGS ||
                            type == ExtendedDataType.FILES
                        ) {
                            TextButton(
                                onClick = onSelectSourceFolder,
                                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp)
                            ) {
                                Text(
                                    text = when {
                                        type == ExtendedDataType.FILES && selectedSourceFolder.isBlank() -> "选择文件或文件夹"
                                        type == ExtendedDataType.FILES -> "来源：$selectedSourceFolder · 编辑选项"
                                        selectedSourceFolder.isBlank() -> "选择来源文件夹"
                                        else -> "来源：$selectedSourceFolder · 更换"
                                    }
                                )
                            }
                        }
                    }
                }
                AnimatedContent(
                    targetState = checked,
                    transitionSpec = {
                        MotionTokens.badgePopEnter(reducedMotion) togetherWith
                            MotionTokens.badgePopExit(reducedMotion)
                    },
                    label = "extCardCheckIcon"
                ) { isChecked ->
                    Icon(
                        imageVector = if (isChecked) {
                            Icons.Rounded.CheckCircle
                        } else {
                            Icons.Rounded.RadioButtonUnchecked
                        },
                        contentDescription = if (isChecked) "已勾选" else "未勾选",
                        tint = checkTint,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            // 相册照片 / 视频专属：排除配置损坏时锁定并引导重置，正常时显示可展开文件夹清单。
            if (mediaKind != null && mediaExclusionCorrupt) {
                Spacer(modifier = Modifier.height(8.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(scheme.errorContainer.copy(alpha = 0.72f))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "已排除文件夹记录已损坏（原记录已保留备份）。为防止误备份此前排除的隐私目录，本项已锁定。",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onErrorContainer
                    )
                    TextButton(
                        onClick = onResetCorruptMediaExclusion,
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp)
                    ) {
                        Text(
                            text = "检查并重置排除配置",
                            color = scheme.error
                        )
                    }
                }
            } else if (mediaKind != null) {
                Spacer(modifier = Modifier.height(8.dp))
                val folders = estimate?.mediaFolders.orEmpty()
                val selectedFolderCount = effectiveStats.selectedFolderCount
                val totalFolderCount = folders.size

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(scheme.surfaceVariant.copy(alpha = 0.48f))
                        .clickable(onClick = onToggleFolderDropdown)
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Folder,
                            contentDescription = null,
                            tint = scheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = when {
                                isEstimating -> "正在扫描${mediaKind.label}文件夹..."
                                estimate?.permissionRequired == true -> "点击授权并扫描${mediaKind.label}文件夹"
                                totalFolderCount == 0 -> "未发现可备份的${mediaKind.label}文件夹"
                                else -> "文件夹筛选：已选 $selectedFolderCount/$totalFolderCount 个文件夹"
                            },
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Icon(
                        imageVector = Icons.Rounded.ExpandMore,
                        contentDescription = if (isFolderDropdownExpanded) "收起文件夹列表" else "展开文件夹列表",
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(20.dp)
                            .graphicsLayer { rotationZ = arrowRotation }
                    )
                }

                AnimatedVisibility(
                    visible = isFolderDropdownExpanded && folders.isNotEmpty(),
                    enter = MotionTokens.expandCollapseEnter(reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion)
                ) {
                    MediaFolderDropdownSection(
                        kind = mediaKind,
                        folders = folders,
                        excludedFolders = excludedMediaFolders,
                        reducedMotion = reducedMotion,
                        onToggleFolder = onToggleMediaFolder,
                        onSelectAll = onSelectAllMediaFolders,
                        onClearAll = onClearAllMediaFolders
                    )
                }
            }
        }
    }

    if (isMd3) {
        Card(
            onClick = onToggleCard,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(
                containerColor = cardBg,
                contentColor = scheme.onSurface
            ),
            border = BorderStroke(1.2.dp, cardBorder),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
        ) {
            Box(modifier = Modifier.padding(13.dp)) {
                cardContent()
            }
        }
        return
    }

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val shadowOffset = 3.dp
    val cornerRadius = 18.dp
    val shape = RoundedCornerShape(cornerRadius)
    val pressOffset by animateDpAsState(
        targetValue = if (isPressed) shadowOffset * 0.65f else 0.dp,
        animationSpec = if (reducedMotion) snap() else MotionTokens.TactilePressDpSpring,
        label = "extCardPressOffset"
    )
    val shadowColor = semantics.shadowColor

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(end = shadowOffset, bottom = shadowOffset)
            .drawBehind {
                val offsetPx = shadowOffset.toPx()
                val radiusPx = cornerRadius.toPx()
                drawRoundRect(
                    color = shadowColor,
                    topLeft = Offset(offsetPx, offsetPx),
                    size = size,
                    cornerRadius = CornerRadius(radiusPx, radiusPx)
                )
            }
            .offset(x = pressOffset, y = pressOffset)
            .clip(shape)
            .background(cardBg, shape)
            .border(BorderStroke(2.dp, cardBorder), shape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onToggleCard
            )
            .padding(13.dp)
    ) {
        cardContent()
    }
}

/**
 * 相册照片或视频卡片内部展开的文件夹多选下拉区域。
 *
 * 仅展示用户关心的简洁信息：「全选 / 全不选」快捷操作，以及每个文件夹的名称、相对路径、文件数量与预计大小；
 * 使用带最大高度约束的 [LazyColumn] 承载文件夹行，避免数百个相册目录造成卡顿或嵌套无限高度崩溃。
 *
 * @param kind 媒体分类（照片或视频）。
 * @param folders 扫描到的文件夹分桶列表。
 * @param excludedFolders 当前取消勾选的文件夹相对路径集合。
 * @param reducedMotion 是否启用减弱动效。
 * @param onToggleFolder 切换单个文件夹勾选状态回调。
 * @param onSelectAll 全选所有文件夹回调。
 * @param onClearAll 取消勾选所有文件夹回调。
 */
@Composable
private fun MediaFolderDropdownSection(
    kind: MediaKind,
    folders: List<MediaFolderBucket>,
    excludedFolders: Set<String>,
    reducedMotion: Boolean,
    onToggleFolder: (MediaFolderBucket) -> Unit,
    onSelectAll: () -> Unit,
    onClearAll: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val unit = if (kind == MediaKind.PHOTOS) "张" else "个"
    val normalizedExcluded = remember(excludedFolders) {
        excludedFolders.mapTo(HashSet(excludedFolders.size)) {
            ExtendedFileOperations.normalizeRelativeFolderPath(it)
        }
    }
    // 对分桶键做稳定去重后缀，防止异常重复 bucketId 触发 LazyColumn key 冲突。
    val folderKeys = remember(folders) {
        val seenCounts = HashMap<String, Int>(folders.size)
        folders.map { bucket ->
            val base = "${bucket.kind.name}:${bucket.bucketId}"
            val seq = seenCounts.getOrDefault(base, 0)
            seenCounts[base] = seq + 1
            if (seq == 0) base else "$base#$seq"
        }
    }
    val colorSpec = MotionTokens.colorSpec(
        durationMillis = MotionTokens.DURATION_FAST,
        reducedMotion = reducedMotion
    )
    val itemFadeSpec = if (reducedMotion) {
        snap<Float>()
    } else {
        tween<Float>(MotionTokens.DURATION_FAST, easing = MotionTokens.SmoothMd3Easing)
    }
    val itemPlacementSpec = if (reducedMotion) snap() else MotionTokens.SmoothPlacementSpring

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(scheme.surface.copy(alpha = 0.72f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        // 顶部快捷操作栏
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "勾选需要备份的文件夹",
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = onSelectAll,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                ) {
                    Text(text = "全选", style = MaterialTheme.typography.labelMedium)
                }
                TextButton(
                    onClick = onClearAll,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                ) {
                    Text(text = "全不选", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))

        // 限制嵌套 LazyColumn 的最大高度，避免在父级 LazyColumn 中触发无限高度约束异常。
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 280.dp)
        ) {
            itemsIndexed(
                items = folders,
                key = { index, _ -> folderKeys[index] },
                contentType = { _, _ -> "media_folder_row" }
            ) { index, bucket ->
                val normalizedPath = ExtendedFileOperations.normalizeRelativeFolderPath(bucket.relativePath)
                val isFolderChecked = normalizedPath !in normalizedExcluded
                val folderTint by animateColorAsState(
                    targetValue = if (isFolderChecked) scheme.primary else scheme.outline,
                    animationSpec = colorSpec,
                    label = "folderCheckTint"
                )
                val folderTextColor by animateColorAsState(
                    targetValue = if (isFolderChecked) scheme.onSurface else scheme.onSurfaceVariant,
                    animationSpec = colorSpec,
                    label = "folderTextColor"
                )
                Column(
                    modifier = Modifier.animateItem(
                        fadeInSpec = itemFadeSpec,
                        placementSpec = itemPlacementSpec,
                        fadeOutSpec = itemFadeSpec
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onToggleFolder(bucket) }
                            .padding(horizontal = 6.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            AnimatedContent(
                                targetState = isFolderChecked,
                                transitionSpec = {
                                    MotionTokens.badgePopEnter(reducedMotion) togetherWith
                                        MotionTokens.badgePopExit(reducedMotion)
                                },
                                label = "folderCheckIcon"
                            ) { checkedState ->
                                Icon(
                                    imageVector = if (checkedState) {
                                        Icons.Rounded.CheckCircle
                                    } else {
                                        Icons.Rounded.RadioButtonUnchecked
                                    },
                                    contentDescription = if (checkedState) "已勾选文件夹" else "未勾选文件夹",
                                    tint = folderTint,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = bucket.displayName,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = if (isFolderChecked) FontWeight.Bold else FontWeight.Normal
                                    ),
                                    color = folderTextColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (bucket.relativePath.isNotBlank()) {
                                    Text(
                                        text = bucket.relativePath,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = scheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                text = formatBytes(bucket.totalSizeBytes),
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = folderTextColor
                            )
                            Text(
                                text = "${bucket.fileCount} $unit",
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant
                            )
                        }
                    }
                    if (index < folders.lastIndex) {
                        HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.25f))
                    }
                }
            }
        }
    }
}

/**
 * 卡片展示用的实时预计大小与文件夹统计汇总模型。
 *
 * @property badgeText 展示在卡片上的可读大小与数量摘要文本。
 * @property selectedFolderCount 相册类卡片当前已勾选的文件夹数量。
 * @property isWarning 是否需要以警示色提示（如缺少权限或全部取消勾选）。
 */
private data class EffectiveCardStats(
    val badgeText: String,
    val selectedFolderCount: Int = 0,
    val isWarning: Boolean = false
)

/**
 * 安全读取指定相册媒体分类的已排除文件夹集合；若持久化 JSON 已损坏则返回 `null`，
 * 以显式锁定状态阻止页面崩溃与静默回退为空集。
 *
 * @param context Android 上下文。
 * @param kind 目标相册媒体分类。
 * @return 已排除文件夹相对路径集合；配置损坏时返回 `null`。
 */
private fun loadExcludedMediaFoldersOrNull(
    context: android.content.Context,
    kind: MediaKind
): Set<String>? = try {
    ExtendedDataSourceStore.excludedMediaFolders(context, kind)
} catch (error: IllegalStateException) {
    Log.w(
        TAG,
        "读取相册排除文件夹配置失败，已进入锁定保护状态: kind=${kind.archiveSubDir}, cause=${error.javaClass.simpleName}"
    )
    null
}

/**
 * 计算单项扩展数据在当前文件夹勾选状态下的预计总字节数。
 * 某相册分类处于损坏锁定状态（排除集为 `null`）时返回 `0L`，拒绝纳入汇总。
 *
 * @param type 扩展数据类型。
 * @param estimate 异步估算结果。
 * @param excludedPhotoFolders 当前取消勾选的照片文件夹相对路径集合（损坏锁定时为 `null`）。
 * @param excludedVideoFolders 当前取消勾选的视频文件夹相对路径集合（损坏锁定时为 `null`）。
 * @return 生效的预计字节数。
 */
private fun computeEffectiveEstimateBytes(
    type: ExtendedDataType,
    estimate: ExtendedDataEstimate,
    excludedPhotoFolders: Set<String>?,
    excludedVideoFolders: Set<String>?
): Long {
    return when (type) {
        ExtendedDataType.PHOTOS -> excludedPhotoFolders?.let {
            sumSelectedFolders(estimate.mediaFolders, it).second
        } ?: 0L

        ExtendedDataType.VIDEOS -> excludedVideoFolders?.let {
            sumSelectedFolders(estimate.mediaFolders, it).second
        } ?: 0L

        else -> estimate.estimatedSizeBytes.coerceAtLeast(0L)
    }
}

/**
 * 计算单张卡片展示的预计大小文案、已选文件夹数及提示状态。
 *
 * @param type 扩展数据类型。
 * @param estimate 异步估算结果。
 * @param excludedMediaFolders 当前排除的媒体文件夹路径集合。
 * @return 格式化后的 [EffectiveCardStats]。
 */
private fun computeEffectiveCardStats(
    type: ExtendedDataType,
    estimate: ExtendedDataEstimate?,
    excludedMediaFolders: Set<String>
): EffectiveCardStats {
    if (estimate == null) {
        return EffectiveCardStats(badgeText = "等待统计")
    }
    if (estimate.permissionRequired) {
        return EffectiveCardStats(
            badgeText = estimate.summaryText.ifBlank { "需授予读取权限" },
            isWarning = true
        )
    }
    if (!estimate.available) {
        return EffectiveCardStats(
            badgeText = estimate.summaryText.ifBlank { "当前不可用" }
        )
    }
    val mediaKind = MediaKind.fromExtendedDataType(type)
    if (mediaKind != null) {
        val (selectedCount, selectedBytes, selectedFolderCount) = sumSelectedFoldersWithCount(
            folders = estimate.mediaFolders,
            excludedFolders = excludedMediaFolders
        )
        val unit = if (mediaKind == MediaKind.PHOTOS) "张" else "个"
        if (estimate.mediaFolders.isNotEmpty() && selectedFolderCount == 0) {
            return EffectiveCardStats(
                badgeText = "未勾选文件夹 · 0 $unit · 0 B",
                selectedFolderCount = 0,
                isWarning = true
            )
        }
        return EffectiveCardStats(
            badgeText = "预计 ${formatBytes(selectedBytes)} · $selectedCount $unit",
            selectedFolderCount = selectedFolderCount
        )
    }
    val summary = estimate.summaryText.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
    return EffectiveCardStats(
        badgeText = "预计 ${formatBytes(estimate.estimatedSizeBytes)}$summary"
    )
}

/**
 * 汇总已勾选相册文件夹的文件数与总字节数。
 *
 * @param folders 扫描到的全部文件夹分桶。
 * @param excludedFolders 用户取消勾选的文件夹路径集合。
 * @return `(文件总数, 字节总数)` 二元组。
 */
private fun sumSelectedFolders(
    folders: List<MediaFolderBucket>,
    excludedFolders: Set<String>
): Pair<Int, Long> {
    val (files, bytes, _) = sumSelectedFoldersWithCount(folders, excludedFolders)
    return files to bytes
}

/**
 * 汇总已勾选相册文件夹的文件数、总字节数与文件夹个数。
 *
 * @param folders 扫描到的全部文件夹分桶。
 * @param excludedFolders 用户取消勾选的文件夹路径集合。
 * @return `(文件总数, 字节总数, 已选文件夹数)` 三元组。
 */
private fun sumSelectedFoldersWithCount(
    folders: List<MediaFolderBucket>,
    excludedFolders: Set<String>
): Triple<Int, Long, Int> {
    val normalizedExcluded = excludedFolders.mapTo(HashSet(excludedFolders.size)) {
        ExtendedFileOperations.normalizeRelativeFolderPath(it)
    }
    var files = 0
    var bytes = 0L
    var folderCount = 0
    for (bucket in folders) {
        val norm = ExtendedFileOperations.normalizeRelativeFolderPath(bucket.relativePath)
        if (norm !in normalizedExcluded) {
            files += bucket.fileCount
            bytes += bucket.totalSizeBytes
            folderCount++
        }
    }
    return Triple(files, bytes, folderCount)
}

/**
 * 判断运行时权限申请结果是否满足指定相册媒体分类（照片或视频）的读取需求。
 *
 * @param grantMap 系统返回的权限授予结果映射。
 * @param kind 目标媒体分类。
 * @return 满足读取条件返回 `true`。
 */
private fun isMediaPermissionGranted(grantMap: Map<String, Boolean>, kind: MediaKind): Boolean {
    val primary = when (kind) {
        MediaKind.PHOTOS -> Manifest.permission.READ_MEDIA_IMAGES
        MediaKind.VIDEOS -> Manifest.permission.READ_MEDIA_VIDEO
    }
    if (grantMap[primary] == true) return true
    if (Build.VERSION.SDK_INT >= 34 && grantMap[Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED] == true) {
        return true
    }
    return Build.VERSION.SDK_INT <= 32 && grantMap[Manifest.permission.READ_EXTERNAL_STORAGE] == true
}

/**
 * 返回指定扩展数据类型需要申请的 Android 运行时权限数组。
 *
 * @param type 目标扩展数据类型。
 * @return 权限数组（无需运行时权限时为空数组）。
 */
@Suppress("DEPRECATION")
private fun permissionsFor(type: ExtendedDataType): Array<String> = when (type) {
    ExtendedDataType.CONTACTS -> arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)
    ExtendedDataType.SMS -> arrayOf(Manifest.permission.READ_SMS)
    ExtendedDataType.CALL_LOGS -> arrayOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)
    ExtendedDataType.PHOTOS -> when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )

        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    ExtendedDataType.VIDEOS -> when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )

        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    ExtendedDataType.PHOTOS_VIDEOS -> when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )

        Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO
        )

        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    ExtendedDataType.WIFI_CONFIG,
    ExtendedDataType.LAUNCHER_LAYOUT,
    ExtendedDataType.NOTES,
    ExtendedDataType.FILES,
    ExtendedDataType.RECORDINGS -> emptyArray()
}

/**
 * 返回扩展数据类型对应的矢量图标。
 *
 * @param type 扩展数据类型。
 * @return Material Rounded 矢量图标。
 */
@Suppress("DEPRECATION")
private fun iconForExtendedType(type: ExtendedDataType): ImageVector = when (type) {
    ExtendedDataType.CONTACTS -> Icons.Rounded.Contacts
    ExtendedDataType.SMS -> Icons.Rounded.Sms
    ExtendedDataType.CALL_LOGS -> Icons.Rounded.Call
    ExtendedDataType.WIFI_CONFIG -> Icons.Rounded.Wifi
    ExtendedDataType.LAUNCHER_LAYOUT -> Icons.Rounded.Dashboard
    ExtendedDataType.NOTES -> Icons.Rounded.EditNote
    ExtendedDataType.RECORDINGS -> Icons.Rounded.Mic
    ExtendedDataType.FILES -> Icons.Rounded.Folder
    ExtendedDataType.PHOTOS -> Icons.Rounded.Photo
    ExtendedDataType.VIDEOS -> Icons.Rounded.VideoLibrary
    ExtendedDataType.PHOTOS_VIDEOS -> Icons.Rounded.PhotoLibrary
}

/**
 * 返回扩展数据类型卡片的中文说明文案。
 *
 * @param type 扩展数据类型。
 * @return 简明中文描述。
 */
@Suppress("DEPRECATION")
private fun descriptionForExtendedType(type: ExtendedDataType): String = when (type) {
    ExtendedDataType.CONTACTS -> "备份通讯录联系人姓名与号码"
    ExtendedDataType.SMS -> "导出短信内容留档"
    ExtendedDataType.CALL_LOGS -> "备份通话记录明细"
    ExtendedDataType.WIFI_CONFIG -> "备份已保存的 Wi-Fi 名称与密码"
    ExtendedDataType.LAUNCHER_LAYOUT -> "备份系统桌面图标排列与小组件布局"
    ExtendedDataType.NOTES -> "选择笔记导出文件夹可免 Root 备份与恢复笔记文件和附件。备份笔记应用数据需 Root，可在“选择备份应用”中勾选笔记应用"
    ExtendedDataType.RECORDINGS -> "选择录音文件夹可免 Root 备份与恢复，兼容不同品牌录音目录。小米录音目录和录音应用数据需 Root，可在“选择备份应用”中勾选录音应用"
    ExtendedDataType.FILES -> "一次备份多个目录中的文件和文件夹，默认分别写回原处"
    ExtendedDataType.PHOTOS -> "按文件夹细选备份相册照片，可排除截图或缓存目录"
    ExtendedDataType.VIDEOS -> "按文件夹细选备份相册视频，实时重算预计体积"
    ExtendedDataType.PHOTOS_VIDEOS -> "备份相册中的照片和视频，范围取决于系统授权"
}
