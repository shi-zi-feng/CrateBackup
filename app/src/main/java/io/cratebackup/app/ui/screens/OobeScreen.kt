package io.cratebackup.app.ui.screens

import android.net.Uri
import io.cratebackup.app.data.RootStoragePathResolver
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
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.VerifiedUser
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
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.OobeModePermissionCheck
import io.cratebackup.app.domain.OobePermissionAction
import io.cratebackup.app.domain.evaluateOobeModePermission
import io.cratebackup.app.domain.resolveInitialOobeMode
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
 * - **第 2 步（2/4 运行模式）**：选择 Root、Shizuku 或无 Root，并复核该模式所需权限。
 * - **第 3 步（3/4 备份目录）**：使用系统选择器、在 Root 模式下浏览内部共享目录，或使用默认目录。
 * - **第 4 步（4/4 后台守护 · 可选）**：电池优化白名单、后台保活通知与夜间自动增量备份；完成前再次复核运行模式权限。
 *
 * @param uiState 当前全局 UI 状态。
 * @param onUpdateThemeStyle 实时切换界面主题风格回调。
 * @param onCheckRoot 重新检测设备 Root 权限回调。
 * @param onCheckShizuku 重新检测 Shizuku 服务状态回调。
 * @param onRequestShizukuPermission 请求 Shizuku 授权回调。
 * @param onVerifyModePermission 在进入目录步骤前挂起复核所选模式的权限，由调用方调度系统 I/O。
 * @param onRefreshBatteryOptimization 返回前台时刷新电池优化白名单状态。
 * @param onCompleteOobe 提交所选模式、目录、主题、保活和计划配置；保存失败时在主线程回传原因及是否返回目录步骤。
 */
@Composable
fun OobeScreen(
    uiState: CrateBackupUiState,
    onUpdateThemeStyle: (AppThemeStyle) -> Unit,
    onCheckRoot: () -> Unit,
    onCheckShizuku: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onVerifyModePermission: suspend (BackupMode) -> OobeModePermissionCheck,
    onRefreshBatteryOptimization: () -> Unit = {},
    onCompleteOobe: (
        mode: BackupMode,
        customDirPath: String?,
        treeUri: String?,
        themeStyle: AppThemeStyle,
        keepAliveEnabled: Boolean,
        enableAutoSchedule: Boolean,
        onFailure: (String, Boolean) -> Unit
    ) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val reducedMotion = rememberReducedMotionEnabled()
    var currentStep by rememberSaveable { mutableIntStateOf(1) }
    var selectedMode by rememberSaveable {
        mutableStateOf(
            resolveInitialOobeMode(
                rootAvailable = uiState.rootAvailable,
                shizukuAvailable = uiState.shizukuAvailable,
                shizukuGranted = uiState.shizukuGranted
            )
        )
    }
    var userHasManuallySelectedMode by rememberSaveable { mutableStateOf(false) }
    var modeValidationError by rememberSaveable { mutableStateOf<String?>(null) }
    var isVerifyingMode by remember { mutableStateOf(false) }
    var selectedTreeUri by rememberSaveable { mutableStateOf(uiState.settings.backupDirTreeUri) }
    var rootDirectory by rememberSaveable { mutableStateOf<String?>(null) }
    var showRootPicker by rememberSaveable { mutableStateOf(false) }
    var directoryError by rememberSaveable { mutableStateOf<String?>(null) }
    var lastDirectoryError by remember { mutableStateOf("") }
    var keepAliveChecked by rememberSaveable { mutableStateOf(false) }
    var autoScheduleChecked by rememberSaveable { mutableStateOf(false) }
    val selectedTheme = uiState.settings.themeStyle

    val modePermissionCheck = evaluateOobeModePermission(
        mode = selectedMode,
        rootAvailable = uiState.rootAvailable,
        shizukuAvailable = uiState.shizukuAvailable,
        shizukuGranted = uiState.shizukuGranted
    )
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

    // 仅在用户尚未手动点选模式时，随异步权限探测结果更新推荐模式，避免覆盖用户显式选择。
    LaunchedEffect(uiState.rootAvailable, uiState.shizukuAvailable, uiState.shizukuGranted) {
        if (currentStep <= 2 && !userHasManuallySelectedMode) {
            selectedMode = resolveInitialOobeMode(
                rootAvailable = uiState.rootAvailable,
                shizukuAvailable = uiState.shizukuAvailable,
                shizukuGranted = uiState.shizukuGranted
            )
        }
    }

    // 权限状态变为可用后自动清除先前残留的校验错误提示。
    LaunchedEffect(modePermissionCheck.isAllowed) {
        if (modePermissionCheck.isAllowed) {
            modeValidationError = null
        }
    }

    // 从外部授权页或系统电池设置返回时静默刷新 Shizuku 与电池白名单状态；
    // 这里故意不自动触发 `su` 检测，以免在无 Root 或已拒绝设备上反复弹出授权提示。
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                onCheckShizuku()
                onRefreshBatteryOptimization()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    /**
     * 将确认后的引导配置交给 ViewModel 异步复核与保存，等待期间禁用完成按钮。
     * 保存失败时回到需要修复的步骤，成功后由持久化状态切换到主界面。
     *
     * @param keepAlive 是否开启后台保活通知。
     * @param autoSchedule 是否开启夜间自动增量备份。
     */
    fun finishOobeWithValidation(keepAlive: Boolean, autoSchedule: Boolean) {
        if (isVerifyingMode) return
        isVerifyingMode = true
        onCompleteOobe(
            selectedMode,
            rootDirectory.takeIf { selectedMode == BackupMode.ROOT },
            selectedTreeUri,
            selectedTheme,
            keepAlive,
            autoSchedule
        ) { reason, directoryFailure ->
            isVerifyingMode = false
            if (directoryFailure) {
                directoryError = reason
                currentStep = 3
            } else {
                modeValidationError = reason
                currentStep = 2
            }
        }
    }

    val directoryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            rootDirectory = null
            selectedTreeUri = uri.toString()
            directoryError = null
        }
    }
    if (showRootPicker && selectedMode == BackupMode.ROOT && uiState.rootAvailable) {
        RootBackupDirectoryDialog(onDismiss = { showRootPicker = false }) { path ->
            showRootPicker = false
            rootDirectory = path
            selectedTreeUri = null
            directoryError = null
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
                        2 -> "2 / 4 · 运行模式"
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
                        text = "选择运行模式",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    CartoonChip(
                        text = "刷新权限",
                        icon = Icons.Rounded.Refresh,
                        containerColor = CrateColors.KraftPaperSurface,
                        onClick = {
                            onCheckRoot()
                            onCheckShizuku()
                        }
                    )
                }

                OobeOptionCard(
                    title = "Root 全量模式",
                    badgeText = if (uiState.rootAvailable) "已就绪" else "需 Root",
                    badgePositive = uiState.rootAvailable,
                    description = "完整备份应用本体、应用数据与登录状态、分身空间与扩展资源，还原后保留本地存档。",
                    selected = selectedMode == BackupMode.ROOT,
                    icon = Icons.Rounded.AdminPanelSettings,
                    onClick = {
                        if (isVerifyingMode) return@OobeOptionCard
                        userHasManuallySelectedMode = true
                        selectedMode = BackupMode.ROOT
                        modeValidationError = null
                    }
                )

                OobeOptionCard(
                    title = "Shizuku 增强模式",
                    badgeText = when {
                        uiState.shizukuGranted -> "已授权"
                        uiState.shizukuAvailable -> "待授权"
                        else -> "未运行"
                    },
                    badgePositive = uiState.shizukuGranted,
                    description = "免 Root 静默安装应用及分包，并支持备份外部应用数据目录。",
                    selected = selectedMode == BackupMode.SHIZUKU,
                    icon = Icons.Rounded.Bolt,
                    onClick = {
                        if (isVerifyingMode) return@OobeOptionCard
                        userHasManuallySelectedMode = true
                        selectedMode = BackupMode.SHIZUKU
                        modeValidationError = null
                    }
                )

                OobeOptionCard(
                    title = "无 Root 轻享模式",
                    badgeText = "零门槛推荐",
                    badgePositive = true,
                    description = "无需额外权限，备份应用安装包与可读外部文件，还原时拉起系统安全安装器。",
                    selected = selectedMode == BackupMode.NON_ROOT,
                    icon = Icons.Rounded.VerifiedUser,
                    onClick = {
                        if (isVerifyingMode) return@OobeOptionCard
                        userHasManuallySelectedMode = true
                        selectedMode = BackupMode.NON_ROOT
                        modeValidationError = null
                    }
                )

                // 所选模式未通过权限校验时展示统一拦截卡片与修复入口，杜绝未授权误点下一步。
                AnimatedVisibility(
                    visible = !modePermissionCheck.isAllowed || modeValidationError != null,
                    enter = MotionTokens.expandCollapseEnter(reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion)
                ) {
                    OobePermissionWarningCard(
                        message = activeWarningText.ifBlank { lastWarningText },
                        actionType = modePermissionCheck.actionType,
                        isBusy = isVerifyingMode,
                        onRequestShizukuPermission = onRequestShizukuPermission,
                        onRefreshRoot = onCheckRoot,
                        onRefreshShizuku = onCheckShizuku,
                        onSwitchToNonRoot = {
                            userHasManuallySelectedMode = true
                            selectedMode = BackupMode.NON_ROOT
                            modeValidationError = null
                        }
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
                            // 固定待校验的模式，避免异步权限结果改变当前确认对象。
                            userHasManuallySelectedMode = true
                            isVerifyingMode = true
                            scope.launch {
                                // 进入下一步前再执行一次实时复核，防止选择后权限恰好被撤销或服务断开。
                                val check = try {
                                    onVerifyModePermission(selectedMode)
                                } finally {
                                    isVerifyingMode = false
                                }
                                if (check.isAllowed) {
                                    modeValidationError = null
                                    if (selectedMode != BackupMode.ROOT) {
                                        rootDirectory = null
                                        showRootPicker = false
                                    }
                                    directoryError = null
                                    currentStep = 3
                                } else {
                                    modeValidationError = check.reason ?: "当前所选模式尚未获得所需权限"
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
                                text = if (selectedTreeUri == null && rootDirectory == null) "默认备份目录" else "已选择备份目录",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = rootDirectory ?: selectedTreeUri?.let { tree ->
                                    RootStoragePathResolver.resolve(tree) ?: Uri.decode(tree.substringAfterLast('/'))
                                } ?: uiState.settings.backupDirPath.ifBlank { "默认应用专属目录" },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.size(10.dp))
                        CartoonButton(
                            text = "系统选择",
                            leadingIcon = Icons.Rounded.FolderOpen,
                            containerColor = CrateColors.KraftPaperSurface,
                            onClick = { directoryPicker.launch(selectedTreeUri?.let(Uri::parse)) }
                        )
                    }
                }

                if (selectedMode == BackupMode.ROOT) {
                    CartoonButton(
                        text = "使用 Root 浏览内部存储",
                        containerColor = CrateColors.KraftPaperSurface,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = uiState.rootAvailable,
                        onClick = { showRootPicker = true }
                    )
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
                    visible = selectedTreeUri != null || rootDirectory != null,
                    enter = MotionTokens.expandCollapseEnter(reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion)
                ) {
                    CartoonButton(
                        text = "改用默认目录",
                        containerColor = CrateColors.KraftPaperSurface,
                        onClick = {
                            rootDirectory = null
                            selectedTreeUri = null
                            directoryError = null
                        }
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
 * OOBE 运行模式权限校验未通过时的内联告警与修复操作卡片。
 *
 * 背景使用四态自适应错误容器色（卡通浅/深与 MD3 浅/深自动匹配高对比文字），
 * 明确提示缺少的具体权限并给出“授权/重新检测”或“切换为无 Root 模式”的快捷入口。
 *
 * @param message 需要展示给用户的中文拦截原因说明。
 * @param actionType 推荐的主修复动作类型。
 * @param isBusy 当前是否正在执行实时权限校验。
 * @param onRequestShizukuPermission 发起 Shizuku 运行时授权请求回调。
 * @param onRefreshRoot 重新检测 Root（`su`）权限回调。
 * @param onRefreshShizuku 重新检测 Shizuku 服务状态回调。
 * @param onSwitchToNonRoot 一键切换为无 Root 轻享模式回调。
 */
@Composable
private fun OobePermissionWarningCard(
    message: String,
    actionType: OobePermissionAction,
    isBusy: Boolean,
    onRequestShizukuPermission: () -> Unit,
    onRefreshRoot: () -> Unit,
    onRefreshShizuku: () -> Unit,
    onSwitchToNonRoot: () -> Unit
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
                        text = "当前模式尚未获得权限，暂不可进入下一步",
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

            when (actionType) {
                OobePermissionAction.REQUEST_SHIZUKU -> {
                    CartoonButton(
                        text = "一键请求 Shizuku 授权",
                        leadingIcon = Icons.Rounded.Bolt,
                        containerColor = CrateColors.StampGreenLight,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isBusy,
                        shadowOffset = 2.dp,
                        onClick = onRequestShizukuPermission
                    )
                }

                OobePermissionAction.REFRESH_ROOT -> {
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

                OobePermissionAction.REFRESH_SHIZUKU -> {
                    CartoonButton(
                        text = "重新检测 Shizuku 状态",
                        leadingIcon = Icons.Rounded.Refresh,
                        containerColor = CrateColors.KraftPaperSurface,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isBusy,
                        shadowOffset = 2.dp,
                        onClick = onRefreshShizuku
                    )
                }

                OobePermissionAction.NONE -> Unit
            }

            if (actionType == OobePermissionAction.REQUEST_SHIZUKU) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CartoonButton(
                        text = "刷新状态",
                        leadingIcon = Icons.Rounded.Refresh,
                        containerColor = CrateColors.KraftPaperSurface,
                        modifier = Modifier.weight(0.45f),
                        enabled = !isBusy,
                        shadowOffset = 2.dp,
                        onClick = onRefreshShizuku
                    )
                    CartoonButton(
                        text = "改用无 Root 模式",
                        containerColor = CrateColors.KraftPaperSurface,
                        modifier = Modifier.weight(0.55f),
                        enabled = !isBusy,
                        shadowOffset = 2.dp,
                        onClick = onSwitchToNonRoot
                    )
                }
            } else {
                CartoonButton(
                    text = "改用无 Root 轻享模式",
                    leadingIcon = Icons.Rounded.VerifiedUser,
                    containerColor = CrateColors.KraftPaperSurface,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isBusy,
                    shadowOffset = 2.dp,
                    onClick = onSwitchToNonRoot
                )
            }
        }
    }
}

/**
 * OOBE 引导页通用单选卡片（同时用于主题选择与三模式选择）。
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
