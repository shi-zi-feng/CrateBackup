package io.cratebackup.app.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.togetherWith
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
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.OobeModePermissionCheck
import io.cratebackup.app.domain.checkRootPermission
import io.cratebackup.app.service.BatteryOptimizationHelper
import io.cratebackup.app.ui.animation.CartoonBoxMascot
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import io.cratebackup.app.viewmodel.CrateBackupUiState
import kotlinx.coroutines.launch

/**
 * 首次启动四步式 OOBE 引导页。
 *
 * - **第 1 步（1/4 视觉主题）**：卡通纸箱工坊 / Material Design 3，点选实时热切换预览。
 * - **第 2 步（2/4 Root 授权）**：实际确认超级用户权限后才允许选择备份目录。
 * - **第 3 步（3/4 备份目录）**：选择并授权备份目录（进入下一步前会复核自定义目录可写性），或沿用默认目录。
 * - **第 4 步（4/4 后台守护 · 可选）**：电池优化白名单、后台保活通知与夜间自动增量备份；完成前再次复核运行模式权限。
 *
 * @param uiState 当前全局 UI 状态。
 * @param onUpdateThemeStyle 实时切换界面主题风格回调。
 * @param onCheckRoot 重新检测设备 Root 权限回调。
 * @param onVerifyModePermission 进入目录选择前在后台复核 Root 授权。
 * @param onRefreshBatteryOptimization 返回前台时刷新电池优化状态。
 * @param onCompleteOobe 完成引导时复核授权并保存配置，失败时回到授权步骤。
 */
@Composable
fun OobeScreen(
    uiState: CrateBackupUiState,
    onUpdateThemeStyle: (AppThemeStyle) -> Unit,
    onCheckRoot: () -> Unit,
    onVerifyModePermission: suspend () -> OobeModePermissionCheck,
    onRefreshBatteryOptimization: () -> Unit = {},
    onCompleteOobe: (
        customDirPath: String?,
        treeUri: String?,
        themeStyle: AppThemeStyle,
        keepAliveEnabled: Boolean,
        enableAutoSchedule: Boolean,
        onPermissionDenied: (String) -> Unit
    ) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val reducedMotion = rememberReducedMotionEnabled()
    var currentStep by rememberSaveable { mutableIntStateOf(1) }
    var modeValidationError by rememberSaveable { mutableStateOf<String?>(null) }
    var isVerifyingMode by remember { mutableStateOf(false) }
    var selectedTreeUri by rememberSaveable { mutableStateOf(uiState.settings.backupDirTreeUri) }
    var directoryError by rememberSaveable { mutableStateOf<String?>(null) }
    var lastDirectoryError by remember { mutableStateOf("") }
    var keepAliveChecked by rememberSaveable { mutableStateOf(false) }
    var autoScheduleChecked by rememberSaveable { mutableStateOf(false) }
    val selectedTheme = uiState.settings.themeStyle

    val modePermissionCheck = checkRootPermission(uiState.rootAvailable)
    val activeWarningText = modeValidationError ?: modePermissionCheck.reason.orEmpty()
    var lastWarningText by remember { mutableStateOf(activeWarningText) }

    // 保留最近一次非空校验/目录错误文案，避免收起动画播放期间文本提前变空闪烁。
    LaunchedEffect(activeWarningText) {
        if (activeWarningText.isNotBlank()) {
            lastWarningText = activeWarningText
        }
    }
    LaunchedEffect(directoryError) {
        val currentError = directoryError
        if (!currentError.isNullOrBlank()) {
            lastDirectoryError = currentError
        }
    }

    // 权限状态变为可用后自动清除先前残留的校验错误提示。
    LaunchedEffect(modePermissionCheck.isAllowed) {
        if (modePermissionCheck.isAllowed) {
            modeValidationError = null
        }
    }

    // 返回时只刷新电池设置，避免反复触发超级用户授权。
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                onRefreshBatteryOptimization()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    /**
     * 在完成引导进入主界面前执行权限复核，防止在后续步骤停留期间权限被回收仍带病进入。
     *
     * @param keepAlive 是否开启后台保活通知。
     * @param autoSchedule 是否开启夜间自动增量备份。
     */
    fun finishOobeWithValidation(keepAlive: Boolean, autoSchedule: Boolean) {
        if (isVerifyingMode) return
        onCompleteOobe(
            uiState.settings.backupDirPath.ifBlank { null },
            selectedTreeUri,
            selectedTheme,
            keepAlive,
            autoSchedule
        ) { reason ->
            modeValidationError = reason
            currentStep = 2
        }
    }

    val directoryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                check(DocumentFile.fromTreeUri(context, uri)?.canWrite() == true) {
                    "所选目录不可写，请重新选择并授予读写权限"
                }
            }.onSuccess {
                selectedTreeUri = uri.toString()
                directoryError = null
            }.onFailure {
                directoryError = "无法访问所选目录，请重新选择并授予读写权限"
            }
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
            AnimatedContent(
                targetState = currentStep,
                transitionSpec = {
                    MotionTokens.metricTickerSpec(
                        forward = targetState >= initialState,
                        reducedMotion = reducedMotion
                    )
                },
                label = "oobeStepChip"
            ) { step ->
                CartoonChip(
                    text = when (step) {
                        1 -> "1 / 4 · 视觉主题"
                        2 -> "2 / 4 · Root 授权"
                        3 -> "3 / 4 · 备份目录"
                        else -> "4 / 4 · 后台守护"
                    },
                    containerColor = CrateColors.TapeAmber
                )
            }
        }

        AnimatedContent(
            targetState = currentStep,
            transitionSpec = {
                MotionTokens.directionalHorizontalSlideSpec(
                    forward = targetState > initialState,
                    reducedMotion = reducedMotion
                )
            },
            label = "oobeStepContent"
        ) { step ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                when (step) {
            1 -> {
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
                                .height(162.dp)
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

                CartoonButton(
                    text = "下一步",
                    leadingIcon = Icons.AutoMirrored.Rounded.ArrowForward,
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { currentStep = 2 }
                )
            }

            2 -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "检查 Root 权限",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    CartoonChip(
                        text = "刷新权限",
                        icon = Icons.Rounded.Refresh,
                        containerColor = CrateColors.KraftPaperSurface,
                        onClick = onCheckRoot
                    )
                }

                OobeOptionCard(
                    title = "超级用户权限",
                    badgeText = if (uiState.rootAvailable) "已就绪" else "待授权",
                    badgePositive = uiState.rootAvailable,
                    description = "CrateBackup 需要 Root 权限才能读取应用私有数据、访问分身空间并恢复应用。点击此处重新检测授权。",
                    selected = uiState.rootAvailable,
                    icon = Icons.Rounded.AdminPanelSettings,
                    onClick = onCheckRoot
                )

                AnimatedVisibility(
                    visible = !modePermissionCheck.isAllowed || modeValidationError != null,
                    enter = MotionTokens.expandCollapseEnter(reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion)
                ) {
                    OobePermissionWarningCard(
                        message = activeWarningText.ifBlank { lastWarningText },
                        isBusy = isVerifyingMode,
                        onRefreshRoot = onCheckRoot
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CartoonButton(
                        text = "上一步",
                        leadingIcon = Icons.AutoMirrored.Rounded.ArrowBack,
                        containerColor = CrateColors.KraftPaperSurface,
                        modifier = Modifier.weight(0.42f),
                        enabled = !isVerifyingMode,
                        onClick = { currentStep = 1 }
                    )
                    CartoonButton(
                        text = if (isVerifyingMode) "正在校验权限..." else "下一步 · 备份目录",
                        leadingIcon = Icons.AutoMirrored.Rounded.ArrowForward,
                        containerColor = CrateColors.TapeAmber,
                        modifier = Modifier.weight(0.58f),
                        enabled = modePermissionCheck.isAllowed && !isVerifyingMode,
                        onClick = {
                            if (isVerifyingMode) return@CartoonButton
                            scope.launch {
                                // 进入下一步前再执行一次实时复核，防止选择后权限恰好被撤销或服务断开。
                                isVerifyingMode = true
                                val check = try {
                                    onVerifyModePermission()
                                } finally {
                                    isVerifyingMode = false
                                }
                                if (check.isAllowed) {
                                    modeValidationError = null
                                    currentStep = 3
                                } else {
                                    modeValidationError = check.reason ?: "请先授予 Root 权限"
                                }
                            }
                        }
                    )
                }
            }

            3 -> {
                Text(
                    text = "选择备份保存目录",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "选择一个便于查找的文件夹保存备份。使用默认应用目录也可继续，稍后可在设置中修改。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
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
                                text = if (selectedTreeUri == null) "默认备份目录" else "已选择备份目录",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = selectedTreeUri?.let { tree ->
                                    runCatching {
                                        DocumentFile.fromTreeUri(context, Uri.parse(tree))?.name
                                    }.getOrNull() ?: Uri.decode(tree.substringAfterLast('/'))
                                } ?: uiState.settings.backupDirPath.ifBlank {
                                    "默认应用专属目录（无需额外授权）"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.size(10.dp))
                        CartoonButton(
                            text = "选择目录",
                            leadingIcon = Icons.Rounded.FolderOpen,
                            containerColor = CrateColors.KraftPaperSurface,
                            onClick = { directoryPicker.launch(selectedTreeUri?.let(Uri::parse)) }
                        )
                    }
                }

                AnimatedVisibility(
                    visible = directoryError != null,
                    enter = MotionTokens.expandCollapseEnter(reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion)
                ) {
                    Text(
                        text = directoryError ?: lastDirectoryError,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                AnimatedVisibility(
                    visible = selectedTreeUri != null,
                    enter = MotionTokens.expandCollapseEnter(reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion)
                ) {
                    CartoonButton(
                        text = "改用默认目录",
                        containerColor = CrateColors.KraftPaperSurface,
                        onClick = { selectedTreeUri = null; directoryError = null }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CartoonButton(
                        text = "上一步",
                        leadingIcon = Icons.AutoMirrored.Rounded.ArrowBack,
                        containerColor = CrateColors.KraftPaperSurface,
                        modifier = Modifier.weight(0.42f),
                        onClick = { currentStep = 2 }
                    )
                    CartoonButton(
                        text = "下一步",
                        leadingIcon = Icons.AutoMirrored.Rounded.ArrowForward,
                        containerColor = CrateColors.TapeAmber,
                        modifier = Modifier.weight(0.58f),
                        onClick = {
                            val tree = selectedTreeUri
                            if (tree != null) {
                                // 若用户沿用了先前保存或已选择的 SAF 目录，推进前再次确认读写权限仍然有效。
                                val writable = runCatching {
                                    DocumentFile.fromTreeUri(context, Uri.parse(tree))?.canWrite() == true
                                }.getOrDefault(false)
                                if (!writable) {
                                    directoryError = "所选目录当前不可写或权限已失效，请重新选择目录或改用默认目录"
                                    return@CartoonButton
                                }
                            }
                            directoryError = null
                            currentStep = 4
                        }
                    )
                }
            }

            else -> {
                // 第 4 步（可选）：后台守护与夜间自动备份。
                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = CrateColors.KraftPaperSurface,
                    contentPadding = PaddingValues(16.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "后台守护与定时备份（可选）",
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Text(
                            text = "防止大文件备份与夜间自动备份被系统省电策略中断，你也可以直接跳过，后续随时在「设置」中开启。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // 一键忽略电池优化白名单。
                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = CrateColors.CreamCard,
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "忽略电池优化白名单",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                            )
                            Text(
                                text = if (uiState.batteryOptimizationIgnored) "已加入系统白名单" else "允许后台持续运行大文件打包",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.size(8.dp))
                        CartoonButton(
                            text = if (uiState.batteryOptimizationIgnored) "已开启" else "去设置",
                            leadingIcon = Icons.Rounded.BatteryChargingFull,
                            enabled = !uiState.batteryOptimizationIgnored,
                            containerColor = CrateColors.StampGreenLight,
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        BatteryOptimizationHelper.buildIgnoreBatteryOptimizationIntent(context)
                                    )
                                }
                            }
                        )
                    }
                }

                // 开启后台保活通知开关。
                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = CrateColors.CreamCard,
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.NotificationsActive,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Column {
                                Text(
                                    text = "开启后台保活通知",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                                )
                                Text(
                                    text = "显示静音守护通知，降低后台被清理概率",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Switch(checked = keepAliveChecked, onCheckedChange = { keepAliveChecked = it })
                    }
                }

                // 开启夜间自动增量备份开关。
                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = CrateColors.CreamCard,
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Schedule,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Column {
                                Text(
                                    text = "开启夜间自动增量备份",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                                )
                                Text(
                                    text = "夜间充电连 Wi-Fi 时自动静默增量备份",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Switch(checked = autoScheduleChecked, onCheckedChange = { autoScheduleChecked = it })
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CartoonButton(
                        text = "跳过并进入",
                        containerColor = CrateColors.KraftPaperSurface,
                        modifier = Modifier.weight(0.45f),
                        enabled = !isVerifyingMode,
                        onClick = { finishOobeWithValidation(keepAlive = false, autoSchedule = false) }
                    )
                    CartoonButton(
                        text = if (isVerifyingMode) "正在校验..." else "完成设置",
                        leadingIcon = Icons.Rounded.CheckCircle,
                        containerColor = CrateColors.TapeAmber,
                        modifier = Modifier.weight(0.55f),
                        enabled = !isVerifyingMode,
                        onClick = {
                            finishOobeWithValidation(
                                keepAlive = keepAliveChecked,
                                autoSchedule = autoScheduleChecked
                            )
                        }
                    )
                }
            }
        }
            }
        }
    }
}

/**
 * 展示 Root 权限检查失败原因，由用户主动重新发起检测，避免重复弹窗。
 * @param message 中文拦截原因。
 * @param isBusy 是否正在复核权限。
 * @param onRefreshRoot 主线程点击回调，权限检查由上层协程执行。
 */
@Composable
private fun OobePermissionWarningCard(
    message: String,
    isBusy: Boolean,
    onRefreshRoot: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = CrateColors.DangerRedLight,
        borderColor = scheme.error,
        contentPadding = PaddingValues(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = "权限校验未通过",
                    tint = scheme.onErrorContainer,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(20.dp)
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "请先授予 Root 权限",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold),
                        color = scheme.onErrorContainer
                    )
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onErrorContainer
                    )
                }
            }

            CartoonButton(
                text = "重新检测 Root 权限",
                leadingIcon = Icons.Rounded.Refresh,
                containerColor = CrateColors.KraftPaperSurface,
                modifier = Modifier.fillMaxWidth(),
                enabled = !isBusy,
                shadowOffset = 2.dp,
                onClick = onRefreshRoot
            )
        }
    }
}

/**
 * OOBE 引导页通用单选卡片（用于主题选择与 Root 授权状态展示）。
 *
 * @param title 选项标题。
 * @param badgeText 右上角状态徽章文案。
 * @param badgePositive 状态徽章是否代表就绪/正向状态。
 * @param description 选项用途说明。
 * @param selected 当前是否处于选中态。
 * @param icon 左侧选项图标。
 * @param onClick 点击选中回调。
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
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val reducedMotion = rememberReducedMotionEnabled()
    // 预先合成不透明选中底色，避免半透明插值色在过渡期间被 CartoonCard 的透明度适配分支截获而硬切。
    val selectedBg = scheme.primaryContainer.copy(alpha = 0.52f).compositeOver(scheme.surfaceContainerLow)
    val animatedBg by animateColorAsState(
        targetValue = if (selected) selectedBg else scheme.surfaceContainerLow,
        animationSpec = MotionTokens.colorSpec(MotionTokens.DURATION_STANDARD, reducedMotion),
        label = "oobeOptionBg"
    )
    val animatedBorder by animateColorAsState(
        targetValue = if (selected) scheme.primary else semantics.borderColor,
        animationSpec = MotionTokens.colorSpec(MotionTokens.DURATION_STANDARD, reducedMotion),
        label = "oobeOptionBorder"
    )
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = animatedBg,
        borderColor = animatedBorder,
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
            AnimatedContent(
                targetState = selected,
                transitionSpec = {
                    MotionTokens.badgePopEnter(reducedMotion) togetherWith
                        MotionTokens.badgePopExit(reducedMotion)
                },
                label = "oobeOptionCheckIcon"
            ) { isSelected ->
                Icon(
                    imageVector = if (isSelected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                    contentDescription = if (isSelected) "已选中" else "未选中",
                    tint = if (isSelected) scheme.primary else scheme.outline,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}
