package io.cratebackup.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.cratebackup.app.ui.screens.ArchiveVaultScreen
import io.cratebackup.app.ui.screens.BackupWorkbenchScreen
import io.cratebackup.app.ui.screens.OobeScreen
import io.cratebackup.app.ui.screens.SettingsScreen
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.viewmodel.CrateBackupViewModel

/**
 * 主界面底部导航标签枚举。
 *
 * @property label 底部栏显示中文名称。
 * @property icon 底部栏矢量图标。
 */
private enum class WorkshopTab(
    val label: String,
    val icon: ImageVector
) {
    /** 主打包工坊（2.5D 动画舞台 + 应用选择轮播）。 */
    WORKBENCH("打包工坊", Icons.Rounded.Inventory2),

    /** 纸箱仓库（归档列表、BLAKE3 校验与一键还原）。 */
    VAULT("纸箱仓库", Icons.Rounded.Archive),

    /** 工坊设置（模式切换、压缩、加密、SAF 目录）。 */
    SETTINGS("设置", Icons.Rounded.Settings)
}

/**
 * CrateBackup 顶层应用根组件。
 *
 * 订阅 [CrateBackupViewModel.uiState]：
 * - 当 `!settings.oobeCompleted` 时进入首次启动引导页 [OobeScreen]。
 * - 完成后展示带卡通底部导航栏的主工作台，并在全局统一弹出 `toastMessage` 提示条。
 *
 * @param viewModel 应用主状态管理 ViewModel。
 */
@Composable
fun CrateBackupApp(
    viewModel: CrateBackupViewModel = viewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var currentTab by rememberSaveable { mutableStateOf(WorkshopTab.WORKBENCH) }

    LaunchedEffect(uiState.toastMessage) {
        val message = uiState.toastMessage
        if (!message.isNullOrBlank()) {
            snackbarHostState.showSnackbar(message)
            viewModel.clearToast()
        }
    }

    if (!uiState.settings.oobeCompleted) {
        Box(modifier = Modifier.fillMaxSize()) {
            OobeScreen(
                uiState = uiState,
                onCheckRoot = viewModel::checkRootStatus,
                onCompleteOobe = { mode, customDirPath, treeUri ->
                    viewModel.completeOobe(mode, customDirPath, treeUri)
                }
            )
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(16.dp)
            ) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = CrateColors.InkOutline,
                    contentColor = CrateColors.CreamCard,
                    shape = RoundedCornerShape(14.dp)
                )
            }
        }
        return
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(CrateColors.KraftPaperLight),
        containerColor = CrateColors.KraftPaperLight,
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = CrateColors.InkOutline,
                    contentColor = CrateColors.CreamCard,
                    shape = RoundedCornerShape(14.dp)
                )
            }
        },
        bottomBar = {
            CartoonBottomNavBar(
                currentTab = currentTab,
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
            when (currentTab) {
                WorkshopTab.WORKBENCH -> {
                    BackupWorkbenchScreen(
                        uiState = uiState,
                        onSelectCategory = viewModel::updateCategoryFilter,
                        onSearchQueryChange = viewModel::updateSearchQuery,
                        onToggleApp = viewModel::toggleAppSelection,
                        onSelectAllVisible = viewModel::selectAllVisible,
                        onClearSelection = viewModel::clearSelection,
                        onRefreshApps = viewModel::refreshApps,
                        onStartBackup = viewModel::startBackup,
                        onCancelBackup = viewModel::cancelBackup
                    )
                }

                WorkshopTab.VAULT -> {
                    ArchiveVaultScreen(
                        uiState = uiState,
                        onRefreshArchives = viewModel::refreshArchives,
                        onVerifyArchive = viewModel::verifyArchive,
                        onRestoreArchive = viewModel::restoreArchive,
                        onDeleteArchive = viewModel::deleteArchive
                    )
                }

                WorkshopTab.SETTINGS -> {
                    SettingsScreen(
                        uiState = uiState,
                        onCheckRoot = viewModel::checkRootStatus,
                        onUpdateBackupMode = viewModel::updateBackupMode,
                        onUpdateCompressionLevel = viewModel::updateCompressionLevel,
                        onUpdateEncryption = viewModel::updateEncryption,
                        onUpdateIncludeSystemApps = viewModel::updateIncludeSystemApps,
                        onUpdateBackupDirectory = viewModel::updateBackupDirectory
                    )
                }
            }
        }
    }
}

/**
 * 卡通纸箱工坊风格底部导航栏。
 *
 * @param currentTab 当前激活标签。
 * @param onSelectTab 切换标签回调。
 */
@Composable
private fun CartoonBottomNavBar(
    currentTab: WorkshopTab,
    onSelectTab: (WorkshopTab) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(CrateColors.KraftPaperSurface)
            .border(width = 2.dp, color = CrateColors.InkOutline)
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
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(pillShape)
                        .background(
                            if (selected) CrateColors.TapeAmber else CrateColors.KraftPaperLight
                        )
                        .border(
                            width = if (selected) 2.dp else 1.5.dp,
                            color = if (selected) CrateColors.InkOutline else CrateColors.CardboardDark.copy(alpha = 0.5f),
                            shape = pillShape
                        )
                        .clickable { onSelectTab(tab) }
                        .padding(vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = tab.icon,
                        contentDescription = tab.label,
                        tint = CrateColors.InkOutline,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = tab.label,
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = CrateColors.InkOutline,
                            fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.SemiBold
                        )
                    )
                }
            }
        }
    }
}
