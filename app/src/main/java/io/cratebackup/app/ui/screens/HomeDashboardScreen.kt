package io.cratebackup.app.ui.screens

import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.ui.animation.CardboardPullToRefreshContainer
import io.cratebackup.app.ui.animation.CartoonBoxMascot
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import io.cratebackup.app.viewmodel.CrateBackupUiState
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 异步查询备份目录所在存储分区的剩余可用字节数。
 *
 * 始终在 [Dispatchers.IO] 执行文件系统探测，避免阻塞主线程。
 *
 * @param context Android 上下文（用于回退外部专属目录）。
 * @param configuredDir 用户或系统配置的备份目录路径。
 * @return 可用空间字节数，异常时返回 0L。
 */
private suspend fun queryBackupUsableSpaceBytes(
    context: Context,
    configuredDir: String
): Long = withContext(Dispatchers.IO) {
    runCatching {
        val candidate = if (configuredDir.isNotBlank()) {
            File(configuredDir)
        } else {
            context.getExternalFilesDir(null) ?: context.filesDir
        }
        val existing = when {
            candidate.exists() -> candidate
            candidate.parentFile?.exists() == true -> candidate.parentFile!!
            else -> context.filesDir
        }
        existing.usableSpace.coerceAtLeast(0L)
    }.getOrDefault(0L)
}

/**
 * 清爽简洁的 CrateBackup 首页仪表盘。
 *
 * 首页不直接平铺冗长的应用列表，而是聚焦三项核心信息：
 * 1. 品牌工坊头图（含迷你卡通纸箱吉祥物与当前 Root/无Root 模式标识）。
 * 2. 存储与体积统计卡片（已备份总大小与归档数、可备份应用总估大小与分类统计、备份目录剩余可用空间及占比条）。
 * 3. 两大核心操作卡片：**「开始备份」**（进入竖版应用选择页）与 **「恢复备份」**（进入纸箱仓库还原页）。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onOpenBackupPicker 点击「开始备份」卡片进入竖版应用选择页回调。
 * @param onOpenRestoreVault 点击「恢复备份」卡片进入纸箱仓库回调。
 * @param onOpenTransferHub 点击「局域网与云端传输」卡片回调。
 * @param onResumeActiveBackup 当已有后台打包任务运行时，点击返回 2.5D 打包舞台回调。
 * @param onRefreshStats 刷新应用与归档统计数据回调。
 */
@Composable
fun HomeDashboardScreen(
    uiState: CrateBackupUiState,
    onOpenBackupPicker: () -> Unit,
    onOpenRestoreVault: () -> Unit,
    onOpenTransferHub: () -> Unit,
    onResumeActiveBackup: () -> Unit,
    onRefreshStats: () -> Unit
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotionEnabled()
    var usableSpaceBytes by remember { mutableLongStateOf(0L) }
    var refreshTriggerToken by remember { mutableIntStateOf(0) }
    var isPullRefreshing by remember { mutableStateOf(false) }

    LaunchedEffect(uiState.settings.backupDirPath, uiState.archives.size, refreshTriggerToken) {
        usableSpaceBytes = queryBackupUsableSpaceBytes(context, uiState.settings.backupDirPath)
    }

    // 协调下拉刷新最小动画展示时长，避免极速扫描时纸箱动画一闪而过。
    LaunchedEffect(refreshTriggerToken) {
        if (refreshTriggerToken > 0) {
            isPullRefreshing = true
            delay(750L)
            isPullRefreshing = false
        }
    }

    val isHomeRefreshing = isPullRefreshing || (refreshTriggerToken > 0 && uiState.isLoadingApps)

    val totalBackedUpBytes = remember(uiState.archives) {
        uiState.archives.sumOf { it.archiveSizeBytes }
    }
    val totalAppsEstimatedBytes = remember(uiState.apps) {
        uiState.apps.sumOf { it.apkSizeBytes.coerceAtLeast(0L) + it.dataSizeBytes.coerceAtLeast(0L) }
    }
    val isMeasuringAppData = remember(uiState.apps) {
        uiState.apps.any { it.dataSizeBytes < 0L }
    }
    val userAppCount = remember(uiState.apps) {
        uiState.apps.count { !it.isSystemApp && !it.isClonedApp }
    }
    val clonedAppCount = remember(uiState.apps) {
        uiState.apps.count { it.isClonedApp }
    }
    val systemAppCount = remember(uiState.apps) {
        uiState.apps.count { it.isSystemApp }
    }

    CardboardPullToRefreshContainer(
        isRefreshing = isHomeRefreshing,
        onRefresh = {
            refreshTriggerToken += 1
            onRefreshStats()
        },
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
        // 1. 顶部品牌工坊横幅（标题 + 模式标签 + 迷你卡通纸箱吉祥物）。
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.KraftPaperSurface,
            contentPadding = PaddingValues(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "CrateBackup",
                        style = MaterialTheme.typography.headlineMedium
                    )
                    Text(
                        text = "高级备份 · 纸箱打包工坊",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CartoonChip(
                            text = when (uiState.settings.mode) {
                                BackupMode.ROOT -> "Root 全量"
                                BackupMode.SHIZUKU -> "Shizuku 增强"
                                BackupMode.NON_ROOT -> "无 Root"
                            },
                            containerColor = if (uiState.settings.mode != BackupMode.NON_ROOT) {
                                CrateColors.StampGreenLight
                            } else {
                                CrateColors.TapeAmber.copy(alpha = 0.5f)
                            },
                            contentColor = CrateColors.InkOutline
                        )
                        AnimatedVisibility(
                            visible = uiState.settings.encryptionEnabled,
                            enter = MotionTokens.badgePopEnter(reducedMotion),
                            exit = MotionTokens.badgePopExit(reducedMotion)
                        ) {
                            CartoonChip(
                                text = "已加密",
                                icon = Icons.Rounded.Lock,
                                containerColor = CrateColors.AcrylicCyan.copy(alpha = 0.35f)
                            )
                        }
                    }
                }
                CartoonBoxMascot(
                    modifier = Modifier.size(width = 104.dp, height = 96.dp)
                )
            }
        }

        // 若有正在运行中的打包任务，提供一键回到 2.5D 打包舞台的快捷横幅。
        AnimatedVisibility(
            visible = uiState.activeBackup.isRunning,
            enter = MotionTokens.expandCollapseEnter(reducedMotion),
            exit = MotionTokens.expandCollapseExit(reducedMotion)
        ) {
            val activeAppName = uiState.activeBackup.currentApp?.appName
            val bannerText = if (!activeAppName.isNullOrBlank()) {
                "打包进行中：$activeAppName（点击查看动画）"
            } else {
                "打包进行中（点击查看动画）"
            }
            CartoonCard(
                modifier = Modifier.fillMaxWidth(),
                containerColor = CrateColors.AcrylicCyan.copy(alpha = 0.25f),
                onClick = onResumeActiveBackup,
                contentPadding = PaddingValues(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        // 横幅底色经 CartoonCard 映射到 primaryContainer，图标与文字统一使用 onPrimaryContainer 保证四态对比度。
                        Icon(
                            imageVector = Icons.Rounded.PlayCircle,
                            contentDescription = null,
                            tint = scheme.onPrimaryContainer
                        )
                        Text(
                            text = bannerText,
                            style = MaterialTheme.typography.titleMedium,
                            color = scheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                        contentDescription = null,
                        tint = scheme.onPrimaryContainer
                    )
                }
            }
        }

        // 2. 存储与体积统计卡片。
        StorageStatsCard(
            totalBackedUpBytes = totalBackedUpBytes,
            archiveCount = uiState.archives.size,
            totalAppsEstimatedBytes = totalAppsEstimatedBytes,
            userAppCount = userAppCount,
            clonedAppCount = clonedAppCount,
            systemAppCount = systemAppCount,
            usableSpaceBytes = usableSpaceBytes,
            isLoadingApps = uiState.isLoadingApps,
            isMeasuringAppData = isMeasuringAppData
        )

        // 3. 两大核心入口卡片：开始备份 & 恢复备份。
        Text(
            text = "快捷操作",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground
        )

        HeroActionCard(
            title = "开始备份",
            subtitle = if (uiState.isLoadingApps) {
                "正在扫描设备应用与估算体积..."
            } else {
                "已发现 ${uiState.apps.size} 个应用 · 约 ${formatBytes(totalAppsEstimatedBytes)}"
            },
            ctaText = "选择应用打包",
            icon = Icons.Rounded.Inventory2,
            containerColor = CrateColors.KraftPaperSurface,
            badgeColor = CrateColors.TapeAmber,
            onClick = onOpenBackupPicker
        )

        HeroActionCard(
            title = "恢复备份",
            subtitle = if (uiState.archives.isEmpty()) {
                "暂无纸箱归档 · 完成打包后可随时一键校验与还原"
            } else {
                "已有 ${uiState.archives.size} 个归档 · 共 ${formatBytes(totalBackedUpBytes)}"
            },
            ctaText = "进入纸箱仓库",
            icon = Icons.Rounded.Restore,
            containerColor = CrateColors.StampGreenLight,
            badgeColor = CrateColors.AcrylicMint,
            onClick = onOpenRestoreVault
        )

        // 紧凑入口卡片：局域网自动发现互传与 FTP 远程备份。
        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            onClick = onOpenTransferHub,
            contentPadding = PaddingValues(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.secondaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SwapHoriz,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Column {
                        Text(
                            text = "局域网与云端传输",
                            style = MaterialTheme.typography.titleMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                                fontWeight = FontWeight.ExtraBold
                            )
                        )
                        Text(
                            text = "扫码一键换机 · WebDAV / SFTP / SMB / FTP",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                    contentDescription = "进入局域网与云端传输",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
        }
    }
}

/**
 * 首页存储与备份体积统计卡片。
 *
 * 刷新入口已升级为首页整页下拉刷新，卡片头部仅保留标题与状态提示。
 *
 * @param totalBackedUpBytes 已备份归档总字节数。
 * @param archiveCount 已有纸箱归档数量。
 * @param totalAppsEstimatedBytes 可备份应用预估总字节数。
 * @param userAppCount 主空间用户应用数。
 * @param clonedAppCount 分身空间应用数。
 * @param systemAppCount 系统应用数。
 * @param usableSpaceBytes 备份目录剩余可用字节数。
 * @param isLoadingApps 是否正在扫描应用。
 * @param isMeasuringAppData 是否正在后台统计应用数据体积。
 */
@Composable
private fun StorageStatsCard(
    totalBackedUpBytes: Long,
    archiveCount: Int,
    totalAppsEstimatedBytes: Long,
    userAppCount: Int,
    clonedAppCount: Int,
    systemAppCount: Int,
    usableSpaceBytes: Long,
    isLoadingApps: Boolean,
    isMeasuringAppData: Boolean
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val reducedMotion = rememberReducedMotionEnabled()
    val totalPool = (totalBackedUpBytes + usableSpaceBytes).coerceAtLeast(1L)
    val usedFraction = (totalBackedUpBytes.toFloat() / totalPool.toFloat()).coerceIn(0f, 1f)

    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = CrateColors.CreamCard,
        contentPadding = PaddingValues(14.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Storage,
                        contentDescription = null,
                        tint = scheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "存储与大小统计",
                        style = MaterialTheme.typography.titleMedium.copy(
                            color = scheme.onSurface,
                            fontWeight = FontWeight.ExtraBold
                        )
                    )
                }
            }

            AnimatedVisibility(
                visible = isMeasuringAppData,
                enter = MotionTokens.expandCollapseEnter(reducedMotion),
                exit = MotionTokens.expandCollapseExit(reducedMotion)
            ) {
                Text(
                    text = "正在后台统计应用数据大小...",
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.primary
                )
            }

            // 三项核心体积指标并列展示。
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SizeMetricTile(
                    title = "已备份总大小",
                    value = formatBytes(totalBackedUpBytes),
                    footnote = "$archiveCount 个纸箱归档",
                    bg = scheme.surfaceContainer,
                    modifier = Modifier.weight(1f)
                )
                SizeMetricTile(
                    title = "可备份总估算",
                    value = if (isLoadingApps) "扫描中..." else formatBytes(totalAppsEstimatedBytes),
                    footnote = "用户$userAppCount · 分身$clonedAppCount · 系统$systemAppCount",
                    bg = scheme.surfaceContainer,
                    modifier = Modifier.weight(1f)
                )
            }

            // 剩余可用空间 + 存储占用进度条。
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "备份目录剩余可用空间",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant
                    )
                    AnimatedContent(
                        targetState = if (usableSpaceBytes > 0L) formatBytes(usableSpaceBytes) else "--",
                        transitionSpec = { MotionTokens.metricTickerSpec(reducedMotion = reducedMotion) },
                        label = "usableSpaceValue"
                    ) { formattedSpace ->
                        Text(
                            text = formattedSpace,
                            style = MaterialTheme.typography.labelLarge.copy(
                                color = semantics.onSuccessContainer,
                                fontWeight = FontWeight.ExtraBold
                            )
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(14.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(scheme.surfaceContainerHigh)
                        .then(
                            if (isMd3) Modifier else Modifier.border(1.5.dp, semantics.borderColor, RoundedCornerShape(8.dp))
                        )
                ) {
                    val visualFraction = if (totalBackedUpBytes > 0L) {
                        usedFraction.coerceAtLeast(0.05f)
                    } else {
                        0f
                    }
                    val animatedFraction by animateFloatAsState(
                        targetValue = visualFraction,
                        animationSpec = MotionTokens.floatSpec(MotionTokens.DURATION_EMPHASIZED, reducedMotion),
                        label = "storageUsedFraction"
                    )
                    // 仅在动画宽度可见时绘制进度填充，保证归零与起涨都能平滑过渡而不闪断。
                    if (animatedFraction > 0.001f) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(animatedFraction.coerceIn(0f, 1f))
                                .fillMaxHeight()
                                .background(scheme.primary)
                        )
                    }
                }
            }
        }
    }
}

/**
 * 统计卡片内的单个体积指标块。
 *
 * @param title 指标标题。
 * @param value 指标主数值。
 * @param footnote 底部辅助说明。
 * @param bg 背景填充色。
 * @param modifier 外部修饰符。
 */
@Composable
private fun SizeMetricTile(
    title: String,
    value: String,
    footnote: String,
    bg: Color,
    modifier: Modifier = Modifier
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val semantics = LocalCrateSemanticColors.current
    val reducedMotion = rememberReducedMotionEnabled()
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(if (isMd3) MaterialTheme.colorScheme.surfaceContainerHigh else bg)
            .then(
                if (isMd3) Modifier else Modifier.border(1.5.dp, semantics.borderColor, shape)
            )
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        AnimatedContent(
            targetState = value,
            transitionSpec = { MotionTokens.metricTickerSpec(reducedMotion = reducedMotion) },
            label = "sizeMetricValue"
        ) { animatedValue ->
            Text(
                text = animatedValue,
                style = MaterialTheme.typography.titleLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Black
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        AnimatedContent(
            targetState = footnote,
            transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
            label = "sizeMetricFootnote"
        ) { animatedFootnote ->
            Text(
                text = animatedFootnote,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * 首页核心大入口卡片（「开始备份」与「恢复备份」）。
 *
 * @param title 卡片主标题。
 * @param subtitle 摘要说明文案。
 * @param ctaText 按钮行动文案。
 * @param icon 主图标。
 * @param containerColor 卡片底色。
 * @param badgeColor 图标与行动按钮高亮色。
 * @param onClick 点击卡片或按钮回调。
 */
@Composable
private fun HeroActionCard(
    title: String,
    subtitle: String,
    ctaText: String,
    icon: ImageVector,
    containerColor: Color,
    badgeColor: Color,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val reducedMotion = rememberReducedMotionEnabled()
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = containerColor,
        onClick = onClick,
        contentPadding = PaddingValues(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(if (isMd3) scheme.primaryContainer else badgeColor)
                        .then(if (isMd3) Modifier else Modifier.border(2.dp, semantics.borderColor, CircleShape)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (isMd3) scheme.onPrimaryContainer else CrateColors.InkOutline,
                        modifier = Modifier.size(28.dp)
                    )
                }
                Spacer(modifier = Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.headlineMedium.copy(
                            color = scheme.onSurface,
                            fontWeight = FontWeight.Black
                        )
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    AnimatedContent(
                        targetState = subtitle,
                        transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                        label = "heroActionSubtitle"
                    ) { animatedSubtitle ->
                        Text(
                            text = animatedSubtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            CartoonButton(
                text = ctaText,
                leadingIcon = if (icon == Icons.Rounded.Inventory2) {
                    Icons.Rounded.Inventory2
                } else {
                    Icons.Rounded.Archive
                },
                containerColor = badgeColor,
                modifier = Modifier.fillMaxWidth(),
                onClick = onClick
            )
        }
    }
}
