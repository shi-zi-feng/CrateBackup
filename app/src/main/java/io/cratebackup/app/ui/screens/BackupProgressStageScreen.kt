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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.BackupStage
import io.cratebackup.app.ui.animation.BackupStageCanvas
import io.cratebackup.app.ui.animation.ChoreographyDirection
import io.cratebackup.app.ui.animation.ChoreographyItem
import io.cratebackup.app.ui.animation.FAST_LANE_SIZE_THRESHOLD_BYTES
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.components.formatSpeed
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.viewmodel.CrateBackupUiState

/**
 * 专属 2.5D 打包动画舞台界面（解耦生产-消费连续编排版）。
 *
 * 后端 Rust 以 100% 满速无休眠运行，前端舞台通过 [BackupStageCanvas] 连续动态倍速（1.0x..2.4x）
 * 逐一演示每个应用的「真实 4×4 图标切片 -> 厚实 4×4×4 卡通亚克力立方体 -> 跃入纸箱 -> 封箱盖章 -> 发运」：
 * - 顶部横向轮播仅展示本次选中的待打包应用队列，自动跟随视觉活跃应用平滑滚动并扫描激光。
 * - 当后端已完成全部打包而动画仍在收尾播放时，在舞台右下角呈现「后台已全部完成 · 跳过动画」悬浮胶囊。
 * - 底部展示真实速率、已处理/总字节数与压缩结果汇总。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onCancelBackup 取消正在进行的打包任务回调。
 * @param onFinishGoHome 打包结束或用户返回首页回调。
 * @param onFinishOpenVault 打包结束后前往纸箱仓库查看归档回调。
 */
@Composable
fun BackupProgressStageScreen(
    uiState: CrateBackupUiState,
    onCancelBackup: () -> Unit,
    onFinishGoHome: () -> Unit,
    onFinishOpenVault: () -> Unit
) {
    val active = uiState.activeBackup
    val batchApps = remember(uiState.apps, uiState.selectedPackages, active.currentApp) {
        val selected = uiState.apps.filter { it.appKey in uiState.selectedPackages }
        if (selected.isNotEmpty()) {
            selected
        } else {
            listOfNotNull(active.currentApp)
        }
    }
    val choreographyItems = remember(batchApps) {
        batchApps.map { app ->
            ChoreographyItem(
                key = app.appKey,
                label = app.appName,
                iconPixelGrid = app.iconPixelGrid,
                accentColors = app.accentColors,
                isFastLane = app.estimatedSizeBytes < FAST_LANE_SIZE_THRESHOLD_BYTES
            )
        }
    }

    val isEngineFinished = !active.isRunning && (
        active.stage == BackupStage.COMPLETED ||
            active.stage == BackupStage.FAILED ||
            active.stage == BackupStage.CANCELLED
        )

    var skipAnimation by remember { mutableStateOf(false) }
    var visualActiveKey by remember { mutableStateOf<String?>(null) }
    var visualCompletedCount by remember { mutableIntStateOf(0) }
    var isVisuallyFinished by remember { mutableStateOf(false) }

    val carouselState = rememberLazyListState()
    val highlightKey = visualActiveKey ?: active.currentApp?.appKey

    // 自动平滑滚动至当前视觉演示的应用卡片。
    LaunchedEffect(highlightKey, batchApps) {
        val targetKey = highlightKey ?: return@LaunchedEffect
        val idx = batchApps.indexOfFirst { it.appKey == targetKey }
        if (idx >= 0) {
            carouselState.animateScrollToItem(index = idx)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 顶部状态栏。
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onFinishGoHome) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "返回首页",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
                Text(
                    text = when {
                        !isEngineFinished -> "正在全速打包中"
                        active.stage == BackupStage.COMPLETED -> "打包已完成"
                        active.stage == BackupStage.CANCELLED -> "打包已取消"
                        active.stage == BackupStage.FAILED -> "打包失败"
                        else -> "打包工坊舞台"
                    },
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Black)
                )
            }
            CartoonChip(
                text = "已封箱 ${visualCompletedCount.coerceAtMost(batchApps.size)}/${batchApps.size}",
                containerColor = CrateColors.KraftPaperSurface
            )
        }

        // 1. 顶部仅含本次打包队列的横向应用卡片轮播（含激光扫描光束）。
        if (batchApps.isNotEmpty()) {
            LazyRow(
                state = carouselState,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(108.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp)
            ) {
                items(
                    items = batchApps,
                    key = { it.appKey }
                ) { app ->
                    val isCurrent = !isVisuallyFinished && highlightKey == app.appKey
                    val isDone = app.appKey in active.completedPackages
                    val isFailed = app.appKey in active.failedPackages

                    StageQueueAppCard(
                        app = app,
                        isCurrent = isCurrent,
                        isLaserScanning = isCurrent,
                        isCompleted = isDone,
                        isFailed = isFailed
                    )
                }
            }
        }

        // 2. 中央全尺寸 2.5D 连续编排舞台 + 悬浮「跳过动画」胶囊。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            BackupStageCanvas(
                direction = ChoreographyDirection.BACKUP,
                items = choreographyItems,
                completedKeys = active.completedPackages,
                failedKeys = active.failedPackages.keys,
                liveChunkIndex = active.chunkIndex,
                liveActiveKey = active.currentApp?.appKey,
                isEngineFinished = isEngineFinished,
                skipAnimation = skipAnimation,
                statusMessage = active.statusMessage,
                onVisualStateChanged = { key, doneCount, done ->
                    visualActiveKey = key
                    visualCompletedCount = doneCount
                    isVisuallyFinished = done
                },
                modifier = Modifier.fillMaxSize()
            )

            // 后台已全部完成但视觉队列仍在收尾时，提供优雅的一键跳过动画按钮。
            if (isEngineFinished && !isVisuallyFinished && !skipAnimation) {
                CartoonChip(
                    text = "后台已全部完成 · 跳过动画",
                    icon = Icons.Rounded.FastForward,
                    containerColor = CrateColors.TapeAmber,
                    contentColor = CrateColors.InkOutline,
                    onClick = { skipAnimation = true },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp)
                )
            }
        }

        // 3. 底部实时性能仪表盘与操作按钮（保留完成态总字节数与压缩汇总）。
        val fallbackBatchBytes = remember(batchApps) {
            batchApps.sumOf { it.estimatedSizeBytes }
        }
        val displayTotalBytes = when {
            active.totalBytes > 0L -> active.totalBytes
            active.stage == BackupStage.COMPLETED -> fallbackBatchBytes
            else -> 0L
        }
        val displayProcessedBytes = when {
            active.bytesProcessed > 0L -> active.bytesProcessed
            active.stage == BackupStage.COMPLETED -> displayTotalBytes
            else -> 0L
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
                    StageMetricColumn(
                        label = if (isEngineFinished) "平均速率" else "实时速率",
                        value = if (active.speedBytesPerSec > 0L) {
                            formatSpeed(active.speedBytesPerSec)
                        } else if (isEngineFinished) {
                            "已完成"
                        } else {
                            "0 MB/s"
                        }
                    )
                    StageMetricColumn(
                        label = "后台进度",
                        value = "${active.completedPackages.size}/${batchApps.size.coerceAtLeast(active.totalApps)}"
                    )
                    StageMetricColumn(
                        label = "已处理 / 总计",
                        value = "${formatBytes(displayProcessedBytes)} / ${formatBytes(displayTotalBytes)}"
                    )
                }

                if (active.statusMessage.isNotBlank()) {
                    val semantics = LocalCrateSemanticColors.current
                    Text(
                        text = active.statusMessage,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            color = if (active.stage == BackupStage.COMPLETED) {
                                semantics.onSuccessContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            fontWeight = if (active.stage == BackupStage.COMPLETED) {
                                FontWeight.Bold
                            } else {
                                FontWeight.Normal
                            }
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (!isEngineFinished) {
                    CartoonButton(
                        text = "取消当前打包",
                        leadingIcon = Icons.Rounded.Close,
                        containerColor = CrateColors.DangerRed,
                        contentColor = Color.White,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onCancelBackup
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CartoonButton(
                            text = "返回首页",
                            leadingIcon = Icons.Rounded.Home,
                            containerColor = CrateColors.KraftPaperSurface,
                            modifier = Modifier.weight(1f),
                            onClick = onFinishGoHome
                        )
                        CartoonButton(
                            text = "查看仓库",
                            leadingIcon = Icons.Rounded.Archive,
                            containerColor = CrateColors.TapeAmber,
                            modifier = Modifier.weight(1f),
                            onClick = onFinishOpenVault
                        )
                    }
                }
            }
        }
    }
}

/**
 * 打包舞台顶部队列中的单个应用状态卡片（带激光扫描光束动效）。
 *
 * @param app 应用元数据。
 * @param isCurrent 是否为当前视觉活跃应用。
 * @param isLaserScanning 是否开启青色激光扫描光束。
 * @param isCompleted 后端是否已打包完成。
 * @param isFailed 后端是否打包失败。
 */
@Composable
private fun StageQueueAppCard(
    app: AppItem,
    isCurrent: Boolean,
    isLaserScanning: Boolean,
    isCompleted: Boolean,
    isFailed: Boolean
) {
    // 仅在当前扫描高亮卡片上运行激光扫频动画，避免队列中其余静止卡片空耗帧调度。
    val laserProgress = if (isLaserScanning) {
        val scanTransition = rememberInfiniteTransition(label = "stageLaserScan")
        val value by scanTransition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "stageLaserBeamY"
        )
        value
    } else {
        0f
    }

    val semantics = LocalCrateSemanticColors.current
    val bg = when {
        isCurrent -> semantics.cyanContainer
        isFailed -> CrateColors.DangerRedLight
        isCompleted -> CrateColors.StampGreenLight
        else -> CrateColors.CreamCard
    }
    val accent = remember(app.accentColors) {
        app.accentColors.firstOrNull()?.let { Color(it) } ?: CrateColors.CardboardLight
    }

    CartoonCard(
        modifier = Modifier
            .width(96.dp)
            .height(100.dp),
        containerColor = bg,
        borderColor = if (isLaserScanning) CrateColors.LaserCyan else semantics.borderColor,
        cornerRadius = 15.dp,
        shadowOffset = 2.dp,
        contentPadding = PaddingValues(6.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithContent {
                    drawContent()
                    if (isLaserScanning) {
                        val beamY = size.height * laserProgress
                        val band = 18f
                        drawRect(
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    CrateColors.LaserCyan.copy(alpha = 0.5f),
                                    Color.Transparent
                                ),
                                startY = (beamY - band).coerceAtLeast(0f),
                                endY = (beamY + band).coerceAtMost(size.height)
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
                    size = 42.dp,
                    fallbackColor = accent
                )
                Text(
                    text = app.appName,
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.ExtraBold
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (app.isClonedApp) app.userLabel else formatBytes(app.estimatedSizeBytes),
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (isCompleted) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(CrateColors.StampGreen)
                        .border(1.5.dp, semantics.borderColor, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DoneAll,
                        contentDescription = "已完成",
                        tint = Color.White,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
        }
    }
}

/**
 * 舞台底部实时统计单列文本。
 *
 * @param label 指标标题。
 * @param value 指标数值。
 */
@Composable
private fun StageMetricColumn(
    label: String,
    value: String
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelLarge.copy(
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.ExtraBold
            )
        )
    }
}
