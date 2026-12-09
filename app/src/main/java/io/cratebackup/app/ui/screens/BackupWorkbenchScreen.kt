package io.cratebackup.app.ui.screens

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.cratebackup.app.domain.AppCategory
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupStage
import io.cratebackup.app.ui.animation.BackupStageCanvas
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.PassphraseDialog
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.components.formatSpeed
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.viewmodel.CrateBackupUiState

/**
 * 判断应用是否命中指定分类筛选条件。
 *
 * @param app 应用元数据。
 * @param category 目标分类枚举。
 * @return 是否属于该分类。
 */
private fun matchesAppCategory(app: AppItem, category: AppCategory): Boolean = when (category) {
    AppCategory.ALL -> true
    AppCategory.USER -> !app.isSystemApp && !app.isClonedApp
    AppCategory.CLONED -> app.isClonedApp
    AppCategory.SYSTEM -> app.isSystemApp
}

/**
 * 主备份打包工坊界面。
 *
 * 布局结构自上而下分为四段：
 * 1. 顶部标题栏 + 模式/加密徽章 + 刷新按钮。
 * 2. 卡通风格横向分类筛选条（全部 / 用户应用 / 分身应用 / 系统应用，实时显示数量）。
 * 3. 横向应用卡片传送轮播（基于 `app.appKey` 独立区分主空间与分身实例，展示分身/系统/数据范围微徽章，
 *    自动滚动至当前备份应用并运行青色激光扫描光束）。
 * 4. 中央 2.5D 等轴测核心动画舞台（[BackupStageCanvas]）与底部控制台。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onSelectCategory 切换应用分类筛选回调。
 * @param onSearchQueryChange 搜索词变更回调。
 * @param onToggleApp 切换单个应用（按 `app.appKey`）勾选状态回调。
 * @param onSelectAllVisible 全选当前分类与搜索条件下可见应用回调。
 * @param onClearSelection 清空全部已选应用回调。
 * @param onRefreshApps 刷新已安装应用列表回调。
 * @param onStartBackup 启动打包备份回调（可携带一次性加密口令）。
 * @param onCancelBackup 取消正在进行的打包备份回调。
 */
@Composable
fun BackupWorkbenchScreen(
    uiState: CrateBackupUiState,
    onSelectCategory: (AppCategory) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onToggleApp: (String) -> Unit,
    onSelectAllVisible: () -> Unit,
    onClearSelection: () -> Unit,
    onRefreshApps: () -> Unit,
    onStartBackup: (passphraseOverride: String?) -> Unit,
    onCancelBackup: () -> Unit
) {
    val active = uiState.activeBackup
    val categoryCounts = remember(uiState.apps) {
        AppCategory.entries.associateWith { category ->
            uiState.apps.count { matchesAppCategory(it, category) }
        }
    }
    val filteredApps = remember(uiState.apps, uiState.selectedCategory, uiState.searchQuery) {
        val q = uiState.searchQuery.trim()
        uiState.apps.filter { app ->
            matchesAppCategory(app, uiState.selectedCategory) && (
                q.isEmpty() ||
                    app.appName.contains(q, ignoreCase = true) ||
                    app.packageName.contains(q, ignoreCase = true) ||
                    app.userLabel.contains(q, ignoreCase = true)
                )
        }
    }
    val selectedEstimatedBytes = remember(uiState.apps, uiState.selectedPackages) {
        uiState.apps
            .asSequence()
            .filter { it.appKey in uiState.selectedPackages }
            .sumOf { it.estimatedSizeBytes }
    }

    val carouselState = rememberLazyListState()
    var showPassphrasePrompt by remember { mutableStateOf(false) }

    // 备份进行中按 appKey 自动平滑滚动至当前正在扫描/打包的应用或分身实例卡片。
    LaunchedEffect(active.currentApp?.appKey, filteredApps) {
        val currentKey = active.currentApp?.appKey ?: return@LaunchedEffect
        val idx = filteredApps.indexOfFirst { it.appKey == currentKey }
        if (idx >= 0) {
            carouselState.animateScrollToItem(index = idx)
        }
    }

    if (showPassphrasePrompt) {
        PassphraseDialog(
            title = "输入本次加密口令",
            subtitle = "已开启 ChaCha20-Poly1305 加密且未设置默认口令，请输入本次归档加密口令。",
            confirmLabel = "开始加密打包",
            onDismiss = { showPassphrasePrompt = false },
            onConfirm = { passphrase ->
                showPassphrasePrompt = false
                onStartBackup(passphrase)
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CrateColors.KraftPaperLight)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 顶部标题栏 + 模式徽章 + 刷新按钮。
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "打包工坊",
                    style = MaterialTheme.typography.headlineMedium
                )
                CartoonChip(
                    text = if (uiState.settings.mode == BackupMode.ROOT) "Root 全量" else "无 Root",
                    containerColor = if (uiState.settings.mode == BackupMode.ROOT) {
                        CrateColors.StampGreenLight
                    } else {
                        CrateColors.TapeAmber.copy(alpha = 0.45f)
                    },
                    contentColor = CrateColors.InkOutline
                )
                if (uiState.settings.encryptionEnabled) {
                    CartoonChip(
                        text = "加密",
                        icon = Icons.Rounded.Lock,
                        containerColor = CrateColors.AcrylicCyan.copy(alpha = 0.35f)
                    )
                }
            }
            IconButton(
                onClick = onRefreshApps,
                enabled = !active.isRunning
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "刷新应用列表",
                    tint = CrateColors.InkOutline
                )
            }
        }

        // 1. 卡通横向分类筛选条（全部 / 用户应用 / 分身应用 / 系统应用）。
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(
                items = AppCategory.entries,
                key = { it.name }
            ) { category ->
                val count = categoryCounts[category] ?: 0
                val selected = uiState.selectedCategory == category
                val chipBg = when {
                    selected -> CrateColors.TapeAmber
                    category == AppCategory.CLONED -> CrateColors.AcrylicViolet.copy(alpha = 0.20f)
                    category == AppCategory.SYSTEM -> CrateColors.KraftPaperDeep
                    else -> CrateColors.KraftPaperSurface
                }
                CartoonChip(
                    text = "${category.label} ($count)",
                    containerColor = chipBg,
                    contentColor = CrateColors.InkOutline,
                    onClick = if (!active.isRunning) {
                        { onSelectCategory(category) }
                    } else {
                        null
                    }
                )
            }
        }

        // 2. 顶部横向应用卡片轮播。
        if (uiState.isLoadingApps) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(132.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        color = CrateColors.CardboardMid,
                        strokeWidth = 3.dp,
                        modifier = Modifier.size(22.dp)
                    )
                    Text(
                        text = "正在扫描主空间、分身与系统应用...",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        } else if (filteredApps.isEmpty()) {
            CartoonCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(122.dp),
                containerColor = CrateColors.KraftPaperSurface
            ) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "当前分类下暂无匹配应用，可切换分类或调整搜索词",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        } else {
            LazyRow(
                state = carouselState,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(136.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp)
            ) {
                items(
                    items = filteredApps,
                    key = { it.appKey }
                ) { app ->
                    val isSelected = app.appKey in uiState.selectedPackages
                    val isCurrent = active.isRunning && active.currentApp?.appKey == app.appKey
                    val isActiveScanning = isCurrent &&
                        (active.stage == BackupStage.SCANNING || active.stage == BackupStage.SLICING)
                    val isCompleted = app.appKey in active.completedPackages
                    val isFailed = app.appKey in active.failedPackages

                    AppCarouselCard(
                        app = app,
                        backupMode = uiState.settings.mode,
                        selected = isSelected,
                        isCurrent = isCurrent,
                        isLaserScanning = isActiveScanning,
                        isCompleted = isCompleted,
                        isFailed = isFailed,
                        enabled = !active.isRunning,
                        onClick = { onToggleApp(app.appKey) }
                    )
                }
            }
        }

        // 3. 中央 2.5D 等轴测核心动画舞台。
        BackupStageCanvas(
            activeBackup = active,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        )

        // 4. 底部工坊控制台。
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            contentPadding = PaddingValues(12.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // 已选汇总提示条 + 实时打包数据仪表。
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "已选 ${uiState.selectedPackages.size} 项 · 预估 ${formatBytes(selectedEstimatedBytes)}",
                        style = MaterialTheme.typography.labelLarge.copy(
                            color = CrateColors.InkOutline,
                            fontWeight = FontWeight.ExtraBold
                        )
                    )
                    val progressPct = (active.progressFraction.coerceIn(0f, 1f) * 100f).toInt()
                    Text(
                        text = if (active.isRunning) {
                            "${formatSpeed(active.speedBytesPerSec)} · $progressPct% · ${active.chunkIndex}/${active.totalChunks}"
                        } else {
                            if (uiState.settings.mode == BackupMode.ROOT) "含数据·保登录" else "仅APK"
                        },
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = if (active.isRunning) CrateColors.CardboardDark else CrateColors.StampGreen,
                            fontWeight = FontWeight.Bold
                        )
                    )
                }

                if (active.isRunning) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val progressPct = (active.progressFraction.coerceIn(0f, 1f) * 100f).toInt()
                        StatMetricBadge(label = "速率", value = formatSpeed(active.speedBytesPerSec))
                        StatMetricBadge(label = "进度", value = "$progressPct%")
                        StatMetricBadge(label = "切片", value = "${active.chunkIndex}/${active.totalChunks}")
                        StatMetricBadge(
                            label = "队列",
                            value = "${active.currentIndex.coerceIn(1, active.totalApps.coerceAtLeast(1))}/${active.totalApps}"
                        )
                    }
                }

                // 搜索框与快捷全选当前分类/清空操作行。
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = uiState.searchQuery,
                        onValueChange = onSearchQueryChange,
                        enabled = !active.isRunning,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        singleLine = true,
                        placeholder = {
                            Text(
                                text = "搜索应用名、包名或分身",
                                style = MaterialTheme.typography.bodyMedium
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        trailingIcon = if (uiState.searchQuery.isNotEmpty()) {
                            {
                                IconButton(onClick = { onSearchQueryChange("") }) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "清除搜索",
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        } else {
                            null
                        },
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = CrateColors.InkOutline,
                            unfocusedBorderColor = CrateColors.CardboardDark,
                            focusedContainerColor = CrateColors.KraftPaperLight,
                            unfocusedContainerColor = CrateColors.KraftPaperLight
                        )
                    )

                    CartoonChip(
                        text = "全选当前分类",
                        icon = Icons.Rounded.SelectAll,
                        containerColor = CrateColors.KraftPaperSurface,
                        onClick = if (!active.isRunning) onSelectAllVisible else null
                    )
                    CartoonChip(
                        text = "清空",
                        containerColor = CrateColors.KraftPaperSurface,
                        onClick = if (!active.isRunning && uiState.selectedPackages.isNotEmpty()) {
                            onClearSelection
                        } else {
                            null
                        }
                    )
                }

                // 主操作按钮：开始打包 / 取消打包。
                if (active.isRunning) {
                    CartoonButton(
                        text = "取消当前打包",
                        leadingIcon = Icons.Rounded.Close,
                        containerColor = CrateColors.DangerRed,
                        contentColor = Color.White,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onCancelBackup
                    )
                } else {
                    val selectedCount = uiState.selectedPackages.size
                    CartoonButton(
                        text = if (selectedCount > 0) {
                            "开始打包备份（$selectedCount 项）"
                        } else {
                            "请先在上方勾选要打包的应用"
                        },
                        leadingIcon = Icons.Rounded.Inventory2,
                        enabled = selectedCount > 0,
                        containerColor = CrateColors.TapeAmber,
                        contentColor = CrateColors.InkOutline,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val needsPassphrase = uiState.settings.encryptionEnabled &&
                                uiState.settings.defaultPassphrase.isBlank()
                            if (needsPassphrase) {
                                showPassphrasePrompt = true
                            } else {
                                onStartBackup(null)
                            }
                        }
                    )
                }
            }
        }
    }
}

/**
 * 顶部轮播中的单个卡通应用卡片。
 *
 * 展示真实应用图标、名称、体积、分身/系统/数据范围微徽章（`分身 #999` / `系统` / `含数据·保登录` / `仅APK`），
 * 并在激活扫描时运行青色发光激光扫过动效。
 *
 * @param app 应用信息模型。
 * @param backupMode 当前全局备份模式（决定数据范围指示标签）。
 * @param selected 是否已勾选待备份。
 * @param isCurrent 是否为当前正在打包的应用实例。
 * @param isLaserScanning 是否开启青色激光扫描光束动效。
 * @param isCompleted 是否在本次批次中已完成打包。
 * @param isFailed 是否在本次批次中打包失败。
 * @param enabled 是否允许点击切换选中。
 * @param onClick 点击回调。
 */
@Composable
private fun AppCarouselCard(
    app: AppItem,
    backupMode: BackupMode,
    selected: Boolean,
    isCurrent: Boolean,
    isLaserScanning: Boolean,
    isCompleted: Boolean,
    isFailed: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val scanTransition = rememberInfiniteTransition(label = "laserScan")
    val laserProgress by scanTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 950, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "laserBeamY"
    )

    val cardBg = when {
        isCurrent -> CrateColors.AcrylicCyan.copy(alpha = 0.24f)
        isFailed -> CrateColors.DangerRedLight
        isCompleted -> CrateColors.StampGreenLight
        selected -> CrateColors.CardboardLight.copy(alpha = 0.45f)
        else -> CrateColors.CreamCard
    }

    val accentColor = remember(app.accentColors) {
        app.accentColors.firstOrNull()?.let { Color(it) } ?: CrateColors.CardboardLight
    }

    CartoonCard(
        modifier = Modifier
            .width(114.dp)
            .height(128.dp),
        containerColor = cardBg,
        borderColor = if (isLaserScanning) CrateColors.LaserCyan else CrateColors.InkOutline,
        cornerRadius = 16.dp,
        shadowOffset = 2.5.dp,
        contentPadding = PaddingValues(7.dp),
        onClick = if (enabled) onClick else null
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithContent {
                    drawContent()
                    if (isLaserScanning) {
                        val beamY = size.height * laserProgress
                        val bandHeight = 20f
                        drawRect(
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    CrateColors.LaserCyan.copy(alpha = 0.48f),
                                    Color.Transparent
                                ),
                                startY = (beamY - bandHeight).coerceAtLeast(0f),
                                endY = (beamY + bandHeight).coerceAtMost(size.height)
                            )
                        )
                        drawLine(
                            color = CrateColors.LaserCyan,
                            start = Offset(0f, beamY),
                            end = Offset(size.width, beamY),
                            strokeWidth = 3.2f
                        )
                    }
                }
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                AppIconImage(
                    packageName = app.packageName,
                    contentDescription = app.appName,
                    size = 40.dp,
                    fallbackColor = accentColor
                )

                Text(
                    text = app.appName,
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = CrateColors.InkOutline,
                        fontWeight = FontWeight.ExtraBold
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                // 分身/系统微徽章行 + 数据范围指示。
                Row(
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (app.isClonedApp) {
                        MicroTagPill(
                            text = app.userLabel,
                            bg = CrateColors.AcrylicViolet.copy(alpha = 0.28f),
                            fg = CrateColors.InkOutline
                        )
                    } else if (app.isSystemApp) {
                        MicroTagPill(
                            text = "系统",
                            bg = CrateColors.KraftPaperDeep,
                            fg = CrateColors.InkSecondary
                        )
                    }
                    MicroTagPill(
                        text = if (backupMode == BackupMode.ROOT) "含数据·保登录" else "仅APK",
                        bg = if (backupMode == BackupMode.ROOT) {
                            CrateColors.StampGreenLight
                        } else {
                            CrateColors.KraftPaperSurface
                        },
                        fg = if (backupMode == BackupMode.ROOT) {
                            CrateColors.StampGreen
                        } else {
                            CrateColors.InkSecondary
                        }
                    )
                }

                Text(
                    text = formatBytes(app.estimatedSizeBytes),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1
                )
            }

            // 右上角粗描边勾选/完成徽章。
            if (selected || isCompleted) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(19.dp)
                        .clip(CircleShape)
                        .background(if (isCompleted) CrateColors.StampGreen else CrateColors.TapeAmber)
                        .border(1.5.dp, CrateColors.InkOutline, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isCompleted) Icons.Rounded.DoneAll else Icons.Rounded.Check,
                        contentDescription = null,
                        tint = if (isCompleted) Color.White else CrateColors.InkOutline,
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
        }
    }
}

/**
 * 卡片内部超紧凑卡通微标签胶囊。
 *
 * @param text 简短标签文案。
 * @param bg 背景填充色。
 * @param fg 文字前景色。
 */
@Composable
private fun MicroTagPill(
    text: String,
    bg: Color,
    fg: Color
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .border(1.dp, CrateColors.InkOutline.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
            .padding(horizontal = 4.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 8.5.sp,
                lineHeight = 10.sp,
                color = fg,
                fontWeight = FontWeight.ExtraBold
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * 底部控制台单项实时统计胶囊。
 *
 * @param label 指标名称。
 * @param value 指标数值文本。
 */
@Composable
private fun StatMetricBadge(
    label: String,
    value: String
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(color = CrateColors.InkMuted)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelLarge.copy(
                color = CrateColors.InkOutline,
                fontWeight = FontWeight.ExtraBold
            )
        )
    }
}
