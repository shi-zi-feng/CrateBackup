package io.cratebackup.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.service.BackupProgressNotificationEffect
import io.cratebackup.app.service.RuntimePermissionHelper
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.screens.AppSelectionScreen
import io.cratebackup.app.ui.screens.ArchiveBrowserScreen
import io.cratebackup.app.ui.screens.ArchiveVaultScreen
import io.cratebackup.app.ui.screens.BackupProgressStageScreen
import io.cratebackup.app.ui.screens.ExtendedBackupScreen
import io.cratebackup.app.ui.screens.HomeDashboardScreen
import io.cratebackup.app.ui.screens.OobeScreen
import io.cratebackup.app.ui.screens.RestoreProgressStageScreen
import io.cratebackup.app.ui.screens.RestoreScopeScreen
import io.cratebackup.app.ui.screens.RestoreSelectionScreen
import io.cratebackup.app.ui.screens.SettingsScreen
import io.cratebackup.app.ui.screens.TransferHubScreen
import io.cratebackup.app.ui.screens.VerifyProgressStageScreen
import io.cratebackup.app.ui.theme.CrateBackupTheme
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import io.cratebackup.app.viewmodel.CrateBackupViewModel
import io.cratebackup.app.viewmodel.VerificationUiState
import java.io.File

/**
 * 顶层底部导航栏标签枚举。
 *
 * @property label 底部栏显示中文名称。
 * @property icon 底部栏矢量图标。
 */
private enum class WorkshopTab(
    val label: String,
    val icon: ImageVector
) {
    /** 首页仪表盘（大小统计 + 开始备份/恢复备份双卡片）。 */
    HOME("首页", Icons.Rounded.Home),

    /** 恢复仓库（按日期分组的备份批次列表、完整性校验与批量还原）。 */
    VAULT("恢复仓库", Icons.Rounded.Archive),

    /** 工坊设置（主题、模式切换、压缩、密码保护、自定义目录）。 */
    SETTINGS("设置", Icons.Rounded.Settings)
}

/**
 * 二级子流程路由枚举（按层级顺序定义，便于驱动方向性左右滑动过渡动画）。
 *
 * @property depth 页面深度，用于判断前进左滑还是返回右滑。
 */
private enum class SubFlowRoute(val depth: Int) {
    /** 顶层主框架（首页 / 恢复仓库 / 设置）。 */
    NONE(0),

    /** 竖版应用多选页面（由首页「开始备份」进入，第 1 步）。 */
    APP_SELECTION(1),

    /** 扩展数据选择页面（备份流程第 2 步，可选）。 */
    BACKUP_EXTENDED_SELECTION(2),

    /** 专属 2.5D 打包动画舞台页面（由「开始打包」进入）。 */
    BACKUP_STAGE(3),

    /** 三步式专项恢复向导第 2 步「选择恢复范围」页面（由纸箱仓库点击某个备份批次进入）。 */
    RESTORE_SCOPE(1),

    /** 三步式专项恢复向导第 3 步「细选恢复明细」页面（由选择恢复范围进入，支持按范围预选与回退重选）。 */
    RESTORE_SELECTION(2),

    /** 反向「拆箱与重建」批量恢复 2.5D 动画舞台页面（由「开始恢复」进入）。 */
    RESTORE_STAGE(3),

    /** 完整性校验（BLAKE3 X 光质检）2.5D 纸箱工厂动画舞台页面（由纸箱仓库「校验」进入）。 */
    VERIFY_STAGE(1),

    /** 局域网与云端传输中心页面。 */
    TRANSFER_HUB(1),

    /** 归档内部文件浏览器与单文件提取页面。 */
    ARCHIVE_BROWSER(3)
}

/**
 * CrateBackup 顶层应用根组件。
 *
 * 订阅 [CrateBackupViewModel.uiState]，外层挂载响应式的 [CrateBackupTheme]：
 * - 当 `!settings.oobeCompleted` 时进入两步式首次引导页 [OobeScreen]，完成时平滑过渡至主框架；
 * - 主框架与子流程之间采用 [MotionTokens.directionalHorizontalSlideSpec] 方向性水平滑动；
 * - 顶层三标签切换采用 [MotionTokens.directionalTabSwitchSpec] 轻量方向性微移。
 *
 * @param viewModel 应用主状态管理 ViewModel。
 * @param onInstallApk 通过宿主 Activity 启动系统安装器，并挂起等待最终安装结果。
 */
@Composable
fun CrateBackupApp(
    onInstallApk: suspend (File) -> Boolean,
    viewModel: CrateBackupViewModel = viewModel()
) {
    BackupProgressNotificationEffect(viewModel)
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var currentTab by rememberSaveable { mutableStateOf(WorkshopTab.HOME) }
    var subFlow by rememberSaveable { mutableStateOf(SubFlowRoute.NONE) }

    // 绑定定制 ROM 应用列表权限新授予监听，确保平板用户在启动弹窗点击允许后立即重扫应用列表。
    DisposableEffect(context, viewModel) {
        val activity = RuntimePermissionHelper.findMainActivity(context)
        activity?.setOnInstalledAppsPermissionGrantedListener {
            viewModel.refreshApps()
        }
        onDispose {
            activity?.setOnInstalledAppsPermissionGrantedListener(null)
        }
    }

    DisposableEffect(viewModel, onInstallApk) {
        viewModel.setSystemApkInstallerLauncher(onInstallApk)
        onDispose {
            viewModel.setSystemApkInstallerLauncher(null)
        }
    }

    LaunchedEffect(uiState.toastMessage) {
        val message = uiState.toastMessage
        if (!message.isNullOrBlank()) {
            snackbarHostState.showSnackbar(message)
            viewModel.clearToast()
        }
    }

    CrateBackupTheme(themeStyle = uiState.settings.themeStyle) {
        val reducedMotion = rememberReducedMotionEnabled()

        BackHandler(enabled = uiState.settings.oobeCompleted && subFlow != SubFlowRoute.NONE) {
            subFlow = when (subFlow) {
                SubFlowRoute.ARCHIVE_BROWSER -> SubFlowRoute.RESTORE_SELECTION
                SubFlowRoute.RESTORE_SELECTION -> SubFlowRoute.RESTORE_SCOPE
                SubFlowRoute.RESTORE_SCOPE,
                SubFlowRoute.VERIFY_STAGE -> {
                    currentTab = WorkshopTab.VAULT
                    SubFlowRoute.NONE
                }
                SubFlowRoute.BACKUP_EXTENDED_SELECTION -> SubFlowRoute.APP_SELECTION
                else -> SubFlowRoute.NONE
            }
        }

        val snackbarBottomPadding by animateDpAsState(
            targetValue = if (uiState.settings.oobeCompleted) 72.dp else 16.dp,
            animationSpec = MotionTokens.dpSpec(
                durationMillis = MotionTokens.DURATION_STANDARD,
                reducedMotion = reducedMotion
            ),
            label = "snackbarBottomPadding"
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
        ) {
            // 引导完成时让 OOBE 微幅左移淡出、主框架从 0.96 缩放淡入，消除冷启首进硬切。
            AnimatedContent(
                targetState = uiState.settings.oobeCompleted,
                transitionSpec = {
                    if (reducedMotion) {
                        EnterTransition.None togetherWith ExitTransition.None
                    } else if (targetState) {
                        (fadeIn(tween(MotionTokens.DURATION_EMPHASIZED, easing = MotionTokens.EmphasizedEasing)) +
                            scaleIn(
                                tween(MotionTokens.DURATION_EMPHASIZED, easing = MotionTokens.EmphasizedEasing),
                                initialScale = 0.96f
                            )) togetherWith (fadeOut(
                            tween(MotionTokens.DURATION_STANDARD, easing = MotionTokens.SmoothMd3Easing)
                        ) + slideOutHorizontally(
                            tween(MotionTokens.DURATION_STANDARD, easing = MotionTokens.SmoothMd3Easing)
                        ) { -it / 10 })
                    } else {
                        MotionTokens.overlayFadeScaleEnter(reducedMotion = false) togetherWith
                            MotionTokens.overlayFadeScaleExit(reducedMotion = false)
                    }
                },
                label = "oobeRootTransition"
            ) { oobeDone ->
                if (!oobeDone) {
                    OobeScreen(
                        uiState = uiState,
                        onUpdateThemeStyle = viewModel::updateThemeStyle,
                        onCheckRoot = viewModel::checkRootStatus,
                        onCheckShizuku = viewModel::checkShizukuStatus,
                        onRequestShizukuPermission = viewModel::requestShizukuPermission,
                        onVerifyModePermission = viewModel::verifyOobeModePermission,
                        onRefreshBatteryOptimization = viewModel::refreshBatteryOptimizationStatus,
                        onCompleteOobe = { mode, customDirPath, treeUri, themeStyle, keepAlive, autoSchedule, onPermissionDenied ->
                            viewModel.completeOobe(
                                mode = mode,
                                customDirPath = customDirPath,
                                treeUri = treeUri,
                                themeStyle = themeStyle,
                                keepAliveEnabled = keepAlive,
                                enableAutoSchedule = autoSchedule,
                                onPermissionDenied = onPermissionDenied
                            )
                        }
                    )
                } else {
                    Box(modifier = Modifier.fillMaxSize()) {
                        AnimatedContent(
                            targetState = subFlow,
                            transitionSpec = {
                                MotionTokens.directionalHorizontalSlideSpec(
                                    forward = targetState.depth >= initialState.depth,
                                    reducedMotion = reducedMotion
                                )
                            },
                            label = "subFlowTransition"
                        ) { activeRoute ->
                            when (activeRoute) {
                                SubFlowRoute.NONE -> {
                                    Scaffold(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(MaterialTheme.colorScheme.background),
                                        containerColor = MaterialTheme.colorScheme.background,
                                        bottomBar = {
                                            AdaptiveBottomNavBar(
                                                currentTab = currentTab,
                                                reducedMotion = reducedMotion,
                                                onSelectTab = { tab ->
                                                    currentTab = tab
                                                    if (tab == WorkshopTab.VAULT) {
                                                        viewModel.refreshArchives()
                                                    }
                                                }
                                            )
                                        }
                                    ) { innerPadding ->
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .statusBarsPadding()
                                                .padding(bottom = innerPadding.calculateBottomPadding())
                                        ) {
                                            AnimatedContent(
                                                targetState = currentTab,
                                                transitionSpec = {
                                                    MotionTokens.directionalTabSwitchSpec(
                                                        forward = targetState.ordinal >= initialState.ordinal,
                                                        reducedMotion = reducedMotion
                                                    )
                                                },
                                                label = "topTabTransition"
                                            ) { tab ->
                                    when (tab) {
                                        WorkshopTab.HOME -> {
                                            HomeDashboardScreen(
                                                uiState = uiState,
                                                onOpenBackupPicker = {
                                                    subFlow = SubFlowRoute.APP_SELECTION
                                                },
                                                onOpenRestoreVault = {
                                                    currentTab = WorkshopTab.VAULT
                                                    viewModel.refreshArchives()
                                                },
                                                onOpenTransferHub = {
                                                    subFlow = SubFlowRoute.TRANSFER_HUB
                                                },
                                                onResumeActiveBackup = {
                                                    subFlow = SubFlowRoute.BACKUP_STAGE
                                                },
                                                onRefreshStats = {
                                                    viewModel.refreshApps()
                                                    viewModel.refreshArchives()
                                                }
                                            )
                                        }

                                        WorkshopTab.VAULT -> {
                                            ArchiveVaultScreen(
                                                uiState = uiState,
                                                onRefreshArchives = viewModel::refreshArchives,
                                                onOpenSession = { sessionId ->
                                                    viewModel.openRestoreSession(sessionId)
                                                    subFlow = SubFlowRoute.RESTORE_SCOPE
                                                },
                                                onVerifySession = { sessionId, passphrase ->
                                                    viewModel.verifySessionArchives(sessionId, passphrase)
                                                    subFlow = SubFlowRoute.VERIFY_STAGE
                                                },
                                                onDeleteSession = viewModel::deleteSession
                                            )
                                        }

                                        WorkshopTab.SETTINGS -> {
                                            SettingsScreen(
                                                settings = uiState.settings,
                                                rootAvailable = uiState.rootAvailable,
                                                shizukuAvailable = uiState.shizukuAvailable,
                                                shizukuGranted = uiState.shizukuGranted,
                                                batteryOptimizationIgnored = uiState.batteryOptimizationIgnored,
                                                onUpdateThemeStyle = viewModel::updateThemeStyle,
                                                onUpdateShowMediaThumbnailsInAnimation = viewModel::updateShowMediaThumbnailsInAnimation,
                                                onCheckRoot = viewModel::checkRootStatus,
                                                onCheckShizuku = viewModel::checkShizukuStatus,
                                                onRequestShizukuPermission = viewModel::requestShizukuPermission,
                                                onUpdateBackupMode = viewModel::updateBackupMode,
                                                onUpdateCompressionLevel = viewModel::updateCompressionLevel,
                                                onUpdatePerformance = viewModel::updatePerformance,
                                                onUpdateEncryption = viewModel::updateEncryption,
                                                onUpdateIncrementalEnabled = viewModel::updateIncrementalEnabled,
                                                onUpdateCdcDedupeEnabled = viewModel::updateCdcDedupeEnabled,
                                                onPruneCdcVault = viewModel::pruneCdcVault,
                                                onUpdateScheduleConfig = viewModel::updateScheduleConfig,
                                                onUpdateKeepAliveEnabled = viewModel::updateKeepAliveConfig,
                                                onUpdateIncludeSystemApps = viewModel::updateIncludeSystemApps,
                                                onUpdateBackupDirectory = viewModel::updateBackupDirectory,
                                                onResetBackupDirectoryToDefault = viewModel::resetBackupDirectoryToDefault,
                                                onOpenTransferHub = {
                                                    subFlow = SubFlowRoute.TRANSFER_HUB
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    SubFlowRoute.APP_SELECTION -> {
                        AppSelectionScreen(
                            uiState = uiState,
                            onNavigateBack = { subFlow = SubFlowRoute.NONE },
                            onSelectCategory = viewModel::updateCategoryFilter,
                            onUpdateSortField = viewModel::updateSortField,
                            onUpdateSortDirection = viewModel::updateSortDirection,
                            onSearchQueryChange = viewModel::updateSearchQuery,
                            onToggleApp = viewModel::toggleAppSelection,
                            onToggleAppApk = viewModel::toggleAppBackupApk,
                            onToggleAppData = viewModel::toggleAppBackupData,
                            onApplyScopeToVisible = viewModel::applyScopeToVisibleApps,
                            onUpdateIncrementalEnabled = viewModel::updateIncrementalEnabled,
                            onSelectAllVisible = viewModel::selectAllVisible,
                            onClearSelection = viewModel::clearSelection,
                            onRefreshApps = viewModel::refreshApps,
                            onNextStepToExtended = {
                                subFlow = SubFlowRoute.BACKUP_EXTENDED_SELECTION
                            }
                        )
                    }

                    SubFlowRoute.BACKUP_EXTENDED_SELECTION -> {
                        ExtendedBackupScreen(
                            uiState = uiState,
                            onNavigateBack = { subFlow = SubFlowRoute.APP_SELECTION },
                            onToggleExtendedType = viewModel::toggleExtendedBackupType,
                            onConfirmStartBackup = { passphraseOverride ->
                                viewModel.startBackup(passphraseOverride)
                                subFlow = SubFlowRoute.BACKUP_STAGE
                            }
                        )
                    }

                    SubFlowRoute.BACKUP_STAGE -> {
                        BackupProgressStageScreen(
                            uiState = uiState,
                            onCancelBackup = viewModel::cancelBackup,
                            onFinishGoHome = {
                                subFlow = SubFlowRoute.NONE
                                currentTab = WorkshopTab.HOME
                                viewModel.refreshArchives()
                            },
                            onFinishOpenVault = {
                                subFlow = SubFlowRoute.NONE
                                currentTab = WorkshopTab.VAULT
                                viewModel.refreshArchives()
                            }
                        )
                    }

                    SubFlowRoute.RESTORE_SCOPE -> {
                        val activeSession = uiState.backupSessions.firstOrNull {
                            it.sessionId == uiState.activeRestoreSessionId
                        }
                        RestoreScopeScreen(
                            session = activeSession,
                            onNavigateBack = {
                                subFlow = SubFlowRoute.NONE
                                currentTab = WorkshopTab.VAULT
                            },
                            onSelectScope = { scope ->
                                viewModel.selectRestoreScope(scope)
                                subFlow = SubFlowRoute.RESTORE_SELECTION
                            }
                        )
                    }

                    SubFlowRoute.RESTORE_SELECTION -> {
                        RestoreSelectionScreen(
                            uiState = uiState,
                            onNavigateBack = {
                                subFlow = SubFlowRoute.RESTORE_SCOPE
                            },
                            onToggleArchive = viewModel::toggleRestoreSelection,
                            onBrowseArchive = { archive, passphrase ->
                                viewModel.openArchiveBrowser(archive, passphrase)
                                subFlow = SubFlowRoute.ARCHIVE_BROWSER
                            },
                            onUpdateArchiveNote = viewModel::updateArchiveNote,
                            onToggleArchiveLock = viewModel::toggleArchiveLock,
                            onSelectAll = viewModel::selectAllRestoreInSession,
                            onClearSelection = viewModel::clearRestoreSelection,
                            onRefreshArchives = viewModel::refreshArchives,
                            onConfirmStartRestore = { passphraseOverride, fileRestoreTarget ->
                                viewModel.startBatchRestore(passphraseOverride, fileRestoreTarget)
                                subFlow = SubFlowRoute.RESTORE_STAGE
                            },
                            restoreScope = uiState.activeRestoreScope,
                            onBackToScope = {
                                subFlow = SubFlowRoute.RESTORE_SCOPE
                            },
                            onApplyScopeSelection = viewModel::applyRestoreSelection
                        )
                    }

                    SubFlowRoute.RESTORE_STAGE -> {
                        RestoreProgressStageScreen(
                            uiState = uiState,
                            onCancelRestore = viewModel::cancelBatchRestore,
                            onFinishGoHome = {
                                subFlow = SubFlowRoute.NONE
                                currentTab = WorkshopTab.HOME
                                viewModel.refreshApps()
                                viewModel.refreshArchives()
                            },
                            onFinishBackToVault = {
                                subFlow = SubFlowRoute.NONE
                                currentTab = WorkshopTab.VAULT
                                viewModel.refreshArchives()
                            }
                        )
                    }

                    SubFlowRoute.VERIFY_STAGE -> {
                        VerifyProgressStageScreen(
                            verifyState = uiState.verifyState,
                            onCancelVerify = viewModel::cancelVerification,
                            onFinishGoHome = {
                                subFlow = SubFlowRoute.NONE
                                currentTab = WorkshopTab.HOME
                                viewModel.refreshArchives()
                            },
                            onFinishBackToVault = {
                                subFlow = SubFlowRoute.NONE
                                currentTab = WorkshopTab.VAULT
                                viewModel.refreshArchives()
                            }
                        )
                    }

                    SubFlowRoute.TRANSFER_HUB -> {
                        TransferHubScreen(
                            uiState = uiState,
                            onNavigateBack = { subFlow = SubFlowRoute.NONE },
                            onStartLanScan = viewModel::startLanPeerScan,
                            onStopLanScan = viewModel::stopLanPeerScan,
                            onStartLanReceiver = viewModel::startLanReceiver,
                            onStopLanReceiver = viewModel::stopLanReceiver,
                            onPinLanPeer = viewModel::pinLanPeer,
                            onUnpinLanPeer = { viewModel.unpinLanPeer(clearPairingCode = false) },
                            onProbeLanPeer = viewModel::probeLanPeer,
                            onUpdateLanTargetHost = viewModel::updateLanTargetHost,
                            onUpdateLanTargetPort = viewModel::updateLanTargetPort,
                            onUpdateLanTargetPairingCode = viewModel::updateLanTargetPairingCode,
                            onClearLanTargetPairingCode = viewModel::clearLanTargetPairingCode,
                            onRegenerateLanPairingCode = viewModel::regenerateLanPairingCode,
                            onUpdateAllowDirectLan = viewModel::updateAllowDirectLan,
                            onUpdateWifiDirectEnabled = viewModel::updateWifiDirectEnabled,
                            onCreateWifiDirectGroup = viewModel::createWifiDirectGroup,
                            onDiscoverWifiDirectPeers = viewModel::discoverWifiDirectPeers,
                            onConnectWifiDirectPeer = viewModel::connectWifiDirectPeer,
                            onSendArchivesToLanPeer = viewModel::sendArchivesToLanPeer,
                            onCancelLanSend = viewModel::cancelLanSend,
                            onLocalNetworkPermissionDenied = viewModel::notifyLocalNetworkPermissionDenied,
                            onGenerateLanQr = viewModel::generateLanPairingQr,
                            onHandleScannedQr = viewModel::handleScannedQrText,
                            onUpdateFtpConfig = viewModel::updateFtpConfig,
                            onTestFtpConnection = viewModel::testFtpConnection,
                            onUploadArchivesToFtp = viewModel::uploadArchivesToFtp,
                            onDownloadFromFtp = viewModel::downloadFromFtp,
                            onUpdateCloudConfig = viewModel::updateCloudConfig,
                            onTestCloudConnection = viewModel::testCloudConnection,
                            onUploadArchivesToCloud = viewModel::uploadArchivesToCloud,
                            onDownloadFromCloud = viewModel::downloadFromCloud
                        )
                    }

                    SubFlowRoute.ARCHIVE_BROWSER -> {
                        ArchiveBrowserScreen(
                            uiState = uiState,
                            onNavigateBack = { subFlow = SubFlowRoute.RESTORE_SELECTION },
                            onExtractFile = viewModel::extractArchiveFile
                        )
                    }
                }
            }

                        VerificationOverlayHost(
                            verification = uiState.verification,
                            showFloatingBanner = uiState.verification.isRunning &&
                                !uiState.verification.dialogVisible &&
                                subFlow != SubFlowRoute.VERIFY_STAGE,
                            reducedMotion = reducedMotion,
                            onOpenVerifyStage = { subFlow = SubFlowRoute.VERIFY_STAGE },
                            onHideDialog = viewModel::hideVerificationDialog,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                                .padding(horizontal = 16.dp, vertical = 78.dp)
                        )
                    }
                }
            }

            // 全局统一 Snackbar 悬浮层（OOBE 完成后平滑抬高以避让底部导航栏）。
            AdaptiveSnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = snackbarBottomPadding)
            )
        }
    }
}

/**
 * 后台完整性校验浮条与进度弹窗宿主，隔离高频进度动画以减少根容器无效重组。
 *
 * @param verification 当前校验任务状态快照。
 * @param showFloatingBanner 是否展示底部后台校验悬浮条。
 * @param reducedMotion 是否开启减弱动效。
 * @param onOpenVerifyStage 点击悬浮条跳转校验舞台页回调。
 * @param onHideDialog 关闭或转入后台检验回调。
 * @param modifier 悬浮条对齐与外边距修饰符。
 */
@Composable
private fun VerificationOverlayHost(
    verification: VerificationUiState,
    showFloatingBanner: Boolean,
    reducedMotion: Boolean,
    onOpenVerifyStage: () -> Unit,
    onHideDialog: () -> Unit,
    modifier: Modifier = Modifier
) {
    val progressFraction = verification.progressFraction.coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(
        targetValue = progressFraction,
        animationSpec = MotionTokens.floatSpec(
            durationMillis = MotionTokens.DURATION_STANDARD,
            reducedMotion = reducedMotion
        ),
        label = "verificationProgress"
    )
    val percent = (progressFraction * 100).toInt()
    val countLabel = "${verification.completedCount} / ${verification.totalCount}"

    AnimatedVisibility(
        visible = showFloatingBanner,
        enter = if (reducedMotion) {
            EnterTransition.None
        } else {
            slideInVertically(tween(MotionTokens.DURATION_STANDARD, easing = MotionTokens.EmphasizedEasing)) { it / 2 } +
                fadeIn(tween(MotionTokens.DURATION_STANDARD, easing = MotionTokens.SmoothMd3Easing))
        },
        exit = if (reducedMotion) {
            ExitTransition.None
        } else {
            slideOutVertically(tween(MotionTokens.DURATION_FAST, easing = MotionTokens.SmoothMd3Easing)) { it / 2 } +
                fadeOut(tween(MotionTokens.DURATION_FAST, easing = MotionTokens.SmoothMd3Easing))
        },
        modifier = modifier
    ) {
        CartoonCard(
            containerColor = CrateColors.CreamCard,
            onClick = onOpenVerifyStage
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "正在后台校验 · ",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    AnimatedContent(
                        targetState = percent,
                        transitionSpec = {
                            MotionTokens.metricTickerSpec(
                                forward = targetState >= initialState,
                                reducedMotion = reducedMotion
                            )
                        },
                        label = "verifyBannerPercent"
                    ) { value ->
                        Text(
                            text = "$value%",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    AnimatedContent(
                        targetState = countLabel,
                        transitionSpec = {
                            MotionTokens.metricTickerSpec(reducedMotion = reducedMotion)
                        },
                        label = "verifyBannerCount"
                    ) { label ->
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = "个归档 · 点击查看进度",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    if (verification.dialogVisible) {
        val statusColor by animateColorAsState(
            targetValue = if (verification.invalidCount > 0) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.primary
            },
            animationSpec = MotionTokens.colorSpec(
                durationMillis = MotionTokens.DURATION_STANDARD,
                reducedMotion = reducedMotion
            ),
            label = "verifyDialogResultColor"
        )
        AlertDialog(
            onDismissRequest = onHideDialog,
            title = {
                AnimatedContent(
                    targetState = verification.isRunning,
                    transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                    label = "verifyDialogTitle"
                ) { running ->
                    Text(if (running) "完整性校验" else "完整性校验完成")
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    AnimatedContent(
                        targetState = "$countLabel 个归档 · $percent%",
                        transitionSpec = {
                            MotionTokens.metricTickerSpec(reducedMotion = reducedMotion)
                        },
                        label = "verifyDialogMetric"
                    ) { summary ->
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    LinearProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier.fillMaxWidth()
                    )
                    AnimatedVisibility(
                        visible = verification.currentAppName.isNotBlank(),
                        enter = MotionTokens.expandCollapseEnter(reducedMotion),
                        exit = MotionTokens.expandCollapseExit(reducedMotion)
                    ) {
                        Text(
                            text = verification.currentAppName,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    AnimatedContent(
                        targetState = verification.statusMessage,
                        transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                        label = "verifyDialogStatus"
                    ) { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    AnimatedContent(
                        targetState = "通过 ${verification.validCount} · 异常 ${verification.invalidCount}",
                        transitionSpec = {
                            MotionTokens.metricTickerSpec(reducedMotion = reducedMotion)
                        },
                        label = "verifyDialogResultCount"
                    ) { resultText ->
                        Text(
                            text = resultText,
                            style = MaterialTheme.typography.labelLarge,
                            color = statusColor
                        )
                    }
                }
            },
            confirmButton = {
                AnimatedContent(
                    targetState = verification.isRunning,
                    transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                    label = "verifyDialogConfirmLabel"
                ) { running ->
                    CartoonButton(
                        text = if (running) "后台检验" else "完成",
                        containerColor = CrateColors.TapeAmber,
                        onClick = onHideDialog
                    )
                }
            }
        )
    }
}

/**
 * 双主题自适应 Snackbar 容器。
 */
@Composable
private fun AdaptiveSnackbarHost(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    SnackbarHost(hostState = hostState, modifier = modifier) { data ->
        Snackbar(
            snackbarData = data,
            containerColor = if (isMd3) MaterialTheme.colorScheme.inverseSurface else CrateColors.InkOutline,
            contentColor = if (isMd3) MaterialTheme.colorScheme.inverseOnSurface else CrateColors.CreamCard,
            shape = RoundedCornerShape(14.dp)
        )
    }
}

/**
 * 双主题自适应底部导航栏。
 *
 * 卡通模式下为选中态切换与点击提供连续色彩、线宽过渡及弹簧按压缩放；MD3 模式复用系统 [NavigationBar]。
 *
 * @param currentTab 当前激活的顶层标签。
 * @param reducedMotion 是否开启减弱动效。
 * @param onSelectTab 选中标签回调。
 */
@Composable
private fun AdaptiveBottomNavBar(
    currentTab: WorkshopTab,
    reducedMotion: Boolean,
    onSelectTab: (WorkshopTab) -> Unit
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    if (isMd3) {
        NavigationBar {
            WorkshopTab.entries.forEach { tab ->
                val selected = tab == currentTab
                NavigationBarItem(
                    selected = selected,
                    onClick = { onSelectTab(tab) },
                    icon = { Icon(imageVector = tab.icon, contentDescription = tab.label) },
                    label = { Text(text = tab.label, style = MaterialTheme.typography.labelMedium) }
                )
            }
        }
        return
    }

    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val colorSpec = MotionTokens.colorSpec(
        durationMillis = MotionTokens.DURATION_STANDARD,
        reducedMotion = reducedMotion
    )
    val dpSpec = MotionTokens.dpSpec(
        durationMillis = MotionTokens.DURATION_FAST,
        reducedMotion = reducedMotion
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainer)
            .border(width = 2.dp, color = semantics.borderColor)
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            WorkshopTab.entries.forEach { tab ->
                val selected = tab == currentTab
                val pillShape = RoundedCornerShape(14.dp)
                val interactionSource = remember { MutableInteractionSource() }
                val isPressed by interactionSource.collectIsPressedAsState()
                val pressScale by animateFloatAsState(
                    targetValue = if (isPressed) 0.94f else 1f,
                    animationSpec = if (reducedMotion) snap() else MotionTokens.TactilePressSpring,
                    label = "navTabScale_${tab.name}"
                )
                val pillBg by animateColorAsState(
                    targetValue = if (selected) semantics.accentContainer else scheme.background,
                    animationSpec = colorSpec,
                    label = "navTabBg_${tab.name}"
                )
                val pillBorderColor by animateColorAsState(
                    targetValue = if (selected) semantics.borderColor else scheme.outlineVariant,
                    animationSpec = colorSpec,
                    label = "navTabBorderColor_${tab.name}"
                )
                val pillBorderWidth by animateDpAsState(
                    targetValue = if (selected) 2.dp else 1.5.dp,
                    animationSpec = dpSpec,
                    label = "navTabBorderWidth_${tab.name}"
                )
                val fg by animateColorAsState(
                    targetValue = if (selected) semantics.onAccentContainer else scheme.onSurface,
                    animationSpec = colorSpec,
                    label = "navTabFg_${tab.name}"
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .graphicsLayer {
                            scaleX = pressScale
                            scaleY = pressScale
                        }
                        .clip(pillShape)
                        .background(pillBg)
                        .border(
                            width = pillBorderWidth,
                            color = pillBorderColor,
                            shape = pillShape
                        )
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            onClick = { onSelectTab(tab) }
                        )
                        .padding(vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = tab.icon,
                        contentDescription = tab.label,
                        tint = fg,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = tab.label,
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = fg,
                            fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.SemiBold
                        )
                    )
                }
            }
        }
    }
}
