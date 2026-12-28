package io.cratebackup.app.ui.screens

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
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
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PermMedia
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.Wifi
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.BackupFailureDetails
import io.cratebackup.app.domain.BackupStage
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.ExtendedVisualFrame
import io.cratebackup.app.extended.ExtendedAnimationVisualProvider
import io.cratebackup.app.ui.animation.BackupStageCanvas
import io.cratebackup.app.ui.animation.ChoreographyDirection
import io.cratebackup.app.ui.animation.ChoreographyItem
import io.cratebackup.app.ui.animation.ChoreographyVisualFrame
import io.cratebackup.app.ui.animation.FAST_LANE_SIZE_THRESHOLD_BYTES
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.BackupFailureDetailDialog
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.RollingCapacityPair
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.components.formatSpeed
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import io.cratebackup.app.viewmodel.CrateBackupUiState
import kotlinx.coroutines.delay

/**
 * 打包舞台顶部队列中的统一任务项模型（同时承载普通应用与扩展数据类型）。
 *
 * @property key 与后端 `ActiveBackupState` 对齐的唯一任务键（应用为 `app.appKey`，扩展数据为 `"0:ext.<type>"`）。
 * @property label 面向用户的中文显示标题。
 * @property subLabel 卡片底部副标题（应用为空间或体积，扩展数据为类别徽标）。
 * @property app 普通应用元数据；扩展数据项为 `null`。
 * @property extendedDataType 扩展数据类型枚举；普通应用项为 `null`。
 * @property iconPixelGrid 默认 4×4（16 色）像素色阵。
 * @property accentColors 备用高亮色板。
 * @property estimatedSizeBytes 估算字节体积（用于底部汇总兜底）。
 * @property isFastLane 是否进入顶部并行快车道（扩展数据统一走主舞台以完整展示模糊缩略图与色阵切片）。
 */
private data class StageBackupQueueEntry(
    val key: String,
    val label: String,
    val subLabel: String,
    val app: AppItem? = null,
    val extendedDataType: ExtendedDataType? = null,
    val iconPixelGrid: List<Int> = emptyList(),
    val accentColors: List<Int> = emptyList(),
    val estimatedSizeBytes: Long = 0L,
    val isFastLane: Boolean = false
)

/**
 * 专属 2.5D 打包动画舞台界面（解耦生产-消费连续编排版，完整支持应用与扩展数据）。
 *
 * [BackupStageCanvas] 根据任务快照独立推进视觉队列，展示图标或模糊缩略图切片、体素装箱、封箱盖章和发运。
 * 视觉快车道按应用估算体积分组，后端并发快照只用于判断该车道内项目的活跃状态。
 * - 顶部横向轮播展示本次选中的应用队列与展开后的扩展数据队列，自动跟随视觉活跃项平滑滚动并扫描激光。
 * - 相册照片/视频在开启模糊缩略图开关时轮换展示隐私模糊缩略图（视频叠加播放角标），非媒体或关闭开关时展示专属矢量卡通图标与配色底板。
 * - 当后端已完成全部打包而动画仍在收尾播放时，在舞台右下角呈现「后台已全部完成 · 跳过动画」悬浮胶囊。
 * - 底部展示真实速率、已处理/总字节数与压缩结果汇总。
 *
 * @param uiState 批次所需的选择、进度与设置快照；页面随 Compose 生命周期消费状态，缩略图不可用时使用默认色阵。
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
    val showMediaThumbnails = uiState.settings.showMediaThumbnailsInAnimation
    val reducedMotion = rememberReducedMotionEnabled()

    // 合并本次选中的应用与展开后的扩展数据队列；严禁将 active.currentApp 放入 remember 键，
    // 防止并发工作线程切换活跃项时高频重建列表并打断顶部 LazyRow 的平滑滚动。
    val selectedBatchEntries = remember(
        uiState.apps,
        uiState.selectedPackages,
        uiState.selectedExtendedTypes,
        uiState.extendedEstimatedSizes
    ) {
        val entries = mutableListOf<StageBackupQueueEntry>()
        val selectedApps = uiState.apps.filter { it.appKey in uiState.selectedPackages }
        for (app in selectedApps) {
            entries.add(
                StageBackupQueueEntry(
                    key = app.appKey,
                    label = app.appName,
                    subLabel = if (app.isClonedApp) app.userLabel else formatBytes(app.estimatedSizeBytes),
                    app = app,
                    iconPixelGrid = app.iconPixelGrid,
                    accentColors = app.accentColors,
                    estimatedSizeBytes = app.estimatedSizeBytes,
                    isFastLane = app.estimatedSizeBytes < FAST_LANE_SIZE_THRESHOLD_BYTES
                )
            )
        }

        // 将勾选的扩展数据展开（兼容历史 PHOTOS_VIDEOS -> PHOTOS / VIDEOS）并按 selectableEntries 固定顺序排列，
        // 与 CrateBackupViewModel.startBackup 执行顺序严格一致，防止用户点击顺序不同导致顶部队列与后端进度错位。
        val expandedExtendedSet = uiState.selectedExtendedTypes
            .flatMap { ExtendedDataType.expandLegacyType(it) }
            .toSet()
        val expandedExtended = ExtendedDataType.selectableEntries.filter { it in expandedExtendedSet }
        for (extType in expandedExtended) {
            val spec = ExtendedAnimationVisualProvider.visualSpec(extType)
            val estBytes = uiState.extendedEstimatedSizes[extType] ?: 0L
            entries.add(
                StageBackupQueueEntry(
                    key = ExtendedAnimationVisualProvider.extendedStageKey(extType),
                    label = extType.label,
                    subLabel = if (estBytes > 0L) formatBytes(estBytes) else spec.badgeLabel,
                    extendedDataType = extType,
                    iconPixelGrid = spec.defaultPixelGrid,
                    accentColors = spec.accentColors,
                    estimatedSizeBytes = estBytes,
                    isFastLane = false
                )
            )
        }
        entries
    }

    // 若外部快捷入口未经过勾选列表直接启动，则仅在 selectedBatchEntries 为空时兜底展示当前活跃任务项。
    val fallbackEntry = remember(selectedBatchEntries.isEmpty(), active.currentApp?.appKey) {
        if (selectedBatchEntries.isNotEmpty()) {
            emptyList()
        } else {
            val fallbackApp = active.currentApp
            if (fallbackApp != null) {
                val detectedExtType = if (fallbackApp.packageName.startsWith("ext.")) {
                    ExtendedDataType.fromSerializedNameOrNull(fallbackApp.packageName.removePrefix("ext."))
                } else {
                    null
                }
                if (detectedExtType != null) {
                    val spec = ExtendedAnimationVisualProvider.visualSpec(detectedExtType)
                    listOf(
                        StageBackupQueueEntry(
                            key = fallbackApp.appKey,
                            label = detectedExtType.label,
                            subLabel = spec.badgeLabel,
                            extendedDataType = detectedExtType,
                            iconPixelGrid = fallbackApp.iconPixelGrid.ifEmpty { spec.defaultPixelGrid },
                            accentColors = fallbackApp.accentColors.ifEmpty { spec.accentColors },
                            estimatedSizeBytes = fallbackApp.estimatedSizeBytes,
                            isFastLane = false
                        )
                    )
                } else {
                    listOf(
                        StageBackupQueueEntry(
                            key = fallbackApp.appKey,
                            label = fallbackApp.appName,
                            subLabel = if (fallbackApp.isClonedApp) fallbackApp.userLabel else formatBytes(fallbackApp.estimatedSizeBytes),
                            app = fallbackApp,
                            iconPixelGrid = fallbackApp.iconPixelGrid,
                            accentColors = fallbackApp.accentColors,
                            estimatedSizeBytes = fallbackApp.estimatedSizeBytes,
                            isFastLane = fallbackApp.estimatedSizeBytes < FAST_LANE_SIZE_THRESHOLD_BYTES
                        )
                    )
                }
            } else {
                emptyList()
            }
        }
    }
    val batchEntries = if (selectedBatchEntries.isNotEmpty()) selectedBatchEntries else fallbackEntry

    // 提前在 Compose 层将后台采样的模糊 Bitmap 安全转换为 ImageBitmap，供顶部轮播卡片与 2.5D 舞台共享。
    val visualFrameCache = remember(active.extendedVisualFrames, showMediaThumbnails) {
        active.extendedVisualFrames.mapValues { (_, frames) ->
            convertExtendedVisualFrames(frames = frames, showThumbnails = showMediaThumbnails)
        }
    }

    val choreographyItems = remember(batchEntries, visualFrameCache) {
        batchEntries.map { entry ->
            val frames = visualFrameCache[entry.key].orEmpty()
            val isVideo = entry.extendedDataType == ExtendedDataType.VIDEOS ||
                frames.any { it.isVideo }
            ChoreographyItem(
                key = entry.key,
                label = entry.label,
                iconPixelGrid = entry.iconPixelGrid,
                accentColors = entry.accentColors,
                isFastLane = entry.isFastLane,
                extendedDataType = entry.extendedDataType,
                isVideo = isVideo,
                visualFrames = frames
            )
        }
    }

    // 上游非主线调度键也可能包含大应用，只将本地视觉快车道中的活跃键交给舞台。
    val liveFastLaneKeys = remember(choreographyItems, uiState.activeBackupFastTrackKeys) {
        choreographyItems.asSequence()
            .filter { it.isFastLane && it.key in uiState.activeBackupFastTrackKeys }
            .map { it.key }
            .toSet()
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
    var showFailureDetailsDialog by remember { mutableStateOf(false) }
    var lastNonZeroFailedCount by remember { mutableIntStateOf(0) }
    var lastNonBlankStatusMessage by remember { mutableStateOf(active.statusMessage) }

    val carouselState = rememberLazyListState()
    val highlightKey = visualActiveKey ?: uiState.activeBackupMainKey ?: active.currentApp?.appKey
    val totalCount = batchEntries.size.coerceAtLeast(active.totalApps)
    val failedCount = active.failedPackages.size
    val backendSucceededCount = active.completedPackages.size

    // 保留退场前最后一次有效失败数与状态文案，避免收起动画期间闪现 0 或空白。
    LaunchedEffect(failedCount) {
        if (failedCount > 0) {
            lastNonZeroFailedCount = failedCount
        }
    }
    LaunchedEffect(active.statusMessage) {
        if (active.statusMessage.isNotBlank()) {
            lastNonBlankStatusMessage = active.statusMessage
        }
    }

    // 将当前批次失败映射组装为完整明细列表（优先复用已持久化记录以保留准确时间戳与空间信息）。
    val activeFailureRecords = remember(
        active.failedPackages,
        batchEntries,
        uiState.backupFailures,
        uiState.settings.mode
    ) {
        if (active.failedPackages.isEmpty()) {
            emptyList()
        } else {
            val knownApps = batchEntries.mapNotNull { entry -> entry.app?.let { entry.key to it } }.toMap()
            val knownLabels = batchEntries.associate { it.key to it.label }
            BackupFailureDetails.mapActiveFailuresToRecords(
                failedPackages = active.failedPackages,
                knownApps = knownApps,
                knownLabels = knownLabels,
                persistedFailures = uiState.backupFailures,
                backupMode = uiState.settings.mode
            )
        }
    }

    if (showFailureDetailsDialog) {
        BackupFailureDetailDialog(
            title = "失败应用明细",
            failures = activeFailureRecords,
            onDismiss = { showFailureDetailsDialog = false }
        )
    }

    // 仅在视觉聚焦键或队列数量变化时平滑滚动至对应卡片，避免高频取消滚动动画。
    LaunchedEffect(highlightKey, batchEntries.size) {
        val targetKey = highlightKey ?: return@LaunchedEffect
        val idx = batchEntries.indexOfFirst { it.key == targetKey }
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
            Row(
                modifier = Modifier.weight(1f, fill = false),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onFinishGoHome) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "返回首页",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
                val titleText = when {
                    !isEngineFinished -> "正在打包"
                    active.stage == BackupStage.COMPLETED -> "打包已完成"
                    active.stage == BackupStage.CANCELLED -> "打包已取消"
                    active.stage == BackupStage.FAILED -> "打包失败"
                    else -> "打包进度"
                }
                AnimatedContent(
                    targetState = titleText,
                    // 关闭尺寸裁剪以防垂直滚动切换时裁剪文字上下边缘。
                    transitionSpec = {
                        MotionTokens.metricTickerSpec(
                            forward = true,
                            reducedMotion = reducedMotion
                        ).using(SizeTransform(clip = false))
                    },
                    contentAlignment = Alignment.CenterStart,
                    label = "backupStageTitle"
                ) { text ->
                    Text(
                        text = text,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Black),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            // 统一计数口径：「已封箱」仅统计成功项，存在失败时明确标注「失败 N」并支持点击查看明细。
            val sealedText = if (failedCount > 0) {
                "已封箱 ${visualCompletedCount.coerceAtMost(totalCount)}/$totalCount · 失败 $failedCount"
            } else {
                "已封箱 ${visualCompletedCount.coerceAtMost(totalCount)}/$totalCount"
            }
            AnimatedContent(
                targetState = sealedText,
                transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion = reducedMotion) },
                contentAlignment = Alignment.CenterEnd,
                label = "backupSealedChip"
            ) { text ->
                CartoonChip(
                    text = text,
                    icon = if (failedCount > 0) Icons.Rounded.ErrorOutline else null,
                    containerColor = if (failedCount > 0) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        CrateColors.KraftPaperSurface
                    },
                    contentColor = if (failedCount > 0) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    onClick = if (failedCount > 0) ({ showFailureDetailsDialog = true }) else null
                )
            }
        }

        // 1. 顶部本次打包队列的横向卡片轮播（含普通应用与扩展数据，同时高亮主线与快车道活跃卡片）。
        if (batchEntries.isNotEmpty()) {
            LazyRow(
                state = carouselState,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(108.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp)
            ) {
                items(
                    items = batchEntries,
                    key = { it.key }
                ) { entry ->
                    val isDone = entry.key in active.completedPackages
                    val isFailed = entry.key in active.failedPackages
                    val isPrimaryCurrent = !isVisuallyFinished && highlightKey == entry.key
                    val isFastTrackActive = !isVisuallyFinished && !isDone && !isFailed &&
                        entry.key in liveFastLaneKeys
                    val isCurrent = isPrimaryCurrent || isFastTrackActive

                    StageQueueAppCard(
                        entry = entry,
                        visualFrames = visualFrameCache[entry.key].orEmpty(),
                        showMediaThumbnails = showMediaThumbnails,
                        isCurrent = isCurrent,
                        isLaserScanning = isPrimaryCurrent,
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
                liveActiveKey = uiState.activeBackupMainKey ?: active.currentApp?.appKey,
                liveActiveFastKeys = liveFastLaneKeys,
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
            androidx.compose.animation.AnimatedVisibility(
                visible = isEngineFinished && !isVisuallyFinished && !skipAnimation,
                enter = stageSkipChipEnter(reducedMotion = reducedMotion),
                exit = stageSkipChipExit(reducedMotion = reducedMotion),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp)
            ) {
                CartoonChip(
                    text = "后台已全部完成 · 跳过动画",
                    icon = Icons.Rounded.FastForward,
                    containerColor = CrateColors.TapeAmber,
                    contentColor = CrateColors.InkOutline,
                    onClick = { skipAnimation = true }
                )
            }
        }

        // 3. 底部实时性能仪表盘与操作按钮（保留完成态总字节数与压缩汇总）。
        val fallbackBatchBytes = remember(batchEntries) {
            batchEntries.sumOf { it.estimatedSizeBytes }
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
                        },
                        animateValue = false
                    )
                    StageMetricColumn(
                        label = "后台进度",
                        value = if (failedCount > 0) {
                            "$backendSucceededCount/$totalCount (失败$failedCount)"
                        } else {
                            "$backendSucceededCount/$totalCount"
                        }
                    )
                    StageCapacityMetricColumn(
                        label = "已处理 / 总计",
                        processedBytes = displayProcessedBytes,
                        totalBytes = displayTotalBytes
                    )
                }

                AnimatedVisibility(
                    visible = active.statusMessage.isNotBlank(),
                    enter = MotionTokens.expandCollapseEnter(reducedMotion = reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion = reducedMotion)
                ) {
                    val semantics = LocalCrateSemanticColors.current
                    val displayStatusMessage = active.statusMessage.ifBlank { lastNonBlankStatusMessage }
                    val targetStatusColor = if (active.stage == BackupStage.COMPLETED) {
                        semantics.onSuccessContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    val statusColor by animateColorAsState(
                        targetValue = targetStatusColor,
                        animationSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion),
                        label = "backupStatusColor"
                    )
                    Text(
                        text = displayStatusMessage,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            color = statusColor,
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

                AnimatedVisibility(
                    visible = failedCount > 0,
                    enter = MotionTokens.expandCollapseEnter(reducedMotion = reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion = reducedMotion)
                ) {
                    val scheme = MaterialTheme.colorScheme
                    val displayFailedCount = if (failedCount > 0) failedCount else lastNonZeroFailedCount
                    CartoonButton(
                        text = "查看失败应用明细 ($displayFailedCount)",
                        leadingIcon = Icons.Rounded.ErrorOutline,
                        containerColor = scheme.errorContainer,
                        contentColor = scheme.onErrorContainer,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { showFailureDetailsDialog = true }
                    )
                }

                AnimatedContent(
                    targetState = isEngineFinished,
                    transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion = reducedMotion) },
                    label = "backupBottomActions"
                ) { finished ->
                    if (!finished) {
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
}

/**
 * 打包舞台顶部队列中的单个任务卡片（支持普通应用图标、扩展数据专属卡通图标与相册模糊缩略图轮换）。
 *
 * @param entry 统一队列任务项（应用或扩展数据）。
 * @param visualFrames 该项可用的视觉帧列表（媒体扩展数据含隐私模糊缩略图）。
 * @param showMediaThumbnails 是否开启「动画显示模糊照片缩略图」开关。
 * @param isCurrent 是否为当前视觉活跃项。
 * @param isLaserScanning 是否开启青色激光扫描光束。
 * @param isCompleted 后端是否已打包完成。
 * @param isFailed 后端是否打包失败。
 */
@Composable
private fun StageQueueAppCard(
    entry: StageBackupQueueEntry,
    visualFrames: List<ChoreographyVisualFrame>,
    showMediaThumbnails: Boolean,
    isCurrent: Boolean,
    isLaserScanning: Boolean,
    isCompleted: Boolean,
    isFailed: Boolean
) {
    val reducedMotion = rememberReducedMotionEnabled()
    val colorSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion)

    // 仅在当前扫描高亮卡片且未开启减弱动效时运行激光扫频，避免静止卡片或无障碍模式下空耗帧调度。
    val laserProgress = if (isLaserScanning && !reducedMotion) {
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
    val scheme = MaterialTheme.colorScheme
    // 先解析为四态不透明语义色再做颜色插值，避免中间帧绕过 CartoonCard 的深浅色映射引发闪白。
    val currentCardBg = if (semantics.cyanContainer.alpha < 0.9f) {
        scheme.primaryContainer.copy(alpha = 0.52f).compositeOver(scheme.surfaceContainerLow)
    } else {
        semantics.cyanContainer
    }
    val targetBg = when {
        isCurrent -> currentCardBg
        isFailed -> scheme.errorContainer
        isCompleted -> semantics.successContainer
        else -> scheme.surfaceContainerLow
    }
    val targetBorderColor = when {
        isLaserScanning -> CrateColors.LaserCyan
        isFailed -> scheme.error
        else -> semantics.borderColor
    }
    val bg by animateColorAsState(
        targetValue = targetBg,
        animationSpec = colorSpec,
        label = "stageCardBg"
    )
    val borderColor by animateColorAsState(
        targetValue = targetBorderColor,
        animationSpec = colorSpec,
        label = "stageCardBorder"
    )
    val accent = remember(entry.accentColors) {
        entry.accentColors.firstOrNull()?.let { Color(it) } ?: CrateColors.CardboardLight
    }

    CartoonCard(
        modifier = Modifier
            .width(96.dp)
            .height(100.dp),
        containerColor = bg,
        borderColor = borderColor,
        cornerRadius = 15.dp,
        shadowOffset = 2.dp,
        contentPadding = PaddingValues(6.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithContent {
                    drawContent()
                    if (isLaserScanning && !reducedMotion) {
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
                val extType = entry.extendedDataType
                if (extType != null) {
                    ExtendedQueueVisualAvatar(
                        extendedDataType = extType,
                        contentDescription = entry.label,
                        visualFrames = visualFrames,
                        showMediaThumbnails = showMediaThumbnails,
                        animateRotation = isCurrent,
                        size = 42.dp
                    )
                } else {
                    AppIconImage(
                        packageName = entry.app?.packageName.orEmpty(),
                        contentDescription = entry.label,
                        size = 42.dp,
                        fallbackColor = accent
                    )
                }
                Text(
                    text = entry.label,
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.ExtraBold
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = entry.subLabel,
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // 拆分为互斥可见性动画，避免完成态切换至失败态退场时徽章颜色闪烁。
            AnimatedVisibility(
                visible = isFailed,
                enter = MotionTokens.badgePopEnter(reducedMotion = reducedMotion),
                exit = MotionTokens.badgePopExit(reducedMotion = reducedMotion),
                modifier = Modifier.align(Alignment.TopEnd)
            ) {
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.error)
                        .border(1.5.dp, semantics.borderColor, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = "备份失败",
                        tint = MaterialTheme.colorScheme.onError,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
            AnimatedVisibility(
                visible = isCompleted && !isFailed,
                enter = MotionTokens.badgePopEnter(reducedMotion = reducedMotion),
                exit = MotionTokens.badgePopExit(reducedMotion = reducedMotion),
                modifier = Modifier.align(Alignment.TopEnd)
            ) {
                Box(
                    modifier = Modifier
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
 * 将后端采样的 [ExtendedVisualFrame] 列表安全转换为舞台与轮播可直接绘制的 [ChoreographyVisualFrame] 列表。
 *
 * 转换时严格校验 `blurredBitmap != null && !blurredBitmap.isRecycled`，防止后台结束/取消回收位图时
 * 触发 Canvas 使用已回收位图异常；当 [showThumbnails] 关闭时自动剥离位图但保留真实/专属 4×4 色阵。
 *
 * @param frames 后端注入的扩展数据视觉帧列表。
 * @param showThumbnails 用户是否开启了「动画显示模糊照片缩略图」开关。
 * @param bitmapCache 可选的 `Bitmap -> ImageBitmap` 复用缓存，避免重复包装未变更的模糊缩略图。
 * @return 可安全复用的舞台视觉帧列表。
 */
internal fun convertExtendedVisualFrames(
    frames: List<ExtendedVisualFrame>?,
    showThumbnails: Boolean,
    bitmapCache: MutableMap<Bitmap, ImageBitmap>? = null
): List<ChoreographyVisualFrame> {
    if (frames.isNullOrEmpty()) return emptyList()
    return frames.map { frame ->
        val safeImageBitmap = if (showThumbnails) {
            val raw = frame.blurredBitmap
            if (raw != null && !raw.isRecycled) {
                bitmapCache?.get(raw) ?: runCatching { raw.asImageBitmap() }.getOrNull()?.also { converted ->
                    bitmapCache?.put(raw, converted)
                }
            } else {
                null
            }
        } else {
            null
        }
        ChoreographyVisualFrame(
            imageBitmap = safeImageBitmap,
            pixelGrid = frame.pixelGrid,
            isVideo = frame.isVideo,
            sourceLabel = frame.sourceLabel
        )
    }
}

/**
 * 打包与恢复顶部队列卡片共用的扩展数据视觉头像组件。
 *
 * 展示规则：
 * - 若开启 [showMediaThumbnails] 且 [visualFrames] 中存在有效模糊缩略图，则展示模糊缩略图；
 *   当前卡片处于活跃态（[animateRotation] 为 `true`）且有多张帧时，按平稳节拍自动轮换展示；
 *   视频类型在右下角叠加精致圆形播放角标。
 * - 若为非媒体扩展数据、开关关闭或尚未解压出媒体文件，则展示该 [extendedDataType] 专属的
 *   Material Rounded 矢量卡通图标与专属配色底板，兼容四态主题（卡通浅/深、MD3 浅/深）。
 *
 * @param extendedDataType 扩展数据类型枚举。
 * @param contentDescription 无障碍描述文本。
 * @param visualFrames 已转换好的视觉帧列表。
 * @param showMediaThumbnails 是否允许展示模糊缩略图。
 * @param animateRotation 是否启用多张模糊缩略图的自动轮换（仅当前活跃卡片开启以节省功耗）。
 * @param size 头像正方形边长。
 */
@Composable
internal fun ExtendedQueueVisualAvatar(
    extendedDataType: ExtendedDataType,
    contentDescription: String,
    visualFrames: List<ChoreographyVisualFrame>,
    showMediaThumbnails: Boolean,
    animateRotation: Boolean,
    size: Dp = 42.dp
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val semantics = LocalCrateSemanticColors.current
    val colorScheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotionEnabled()
    val avatarShape = RoundedCornerShape(12.dp)
    val borderColor = if (isMd3) colorScheme.outlineVariant else semantics.borderColor
    val borderWidth = if (isMd3) 1.dp else 1.5.dp

    val bitmapFrames = remember(visualFrames, showMediaThumbnails) {
        if (showMediaThumbnails) {
            visualFrames.filter { it.imageBitmap != null }
        } else {
            emptyList()
        }
    }

    var activeFrameIdx by remember(bitmapFrames.size) { mutableIntStateOf(0) }
    LaunchedEffect(animateRotation, reducedMotion, bitmapFrames.size) {
        // 减弱动效时停用多帧自动轮换，仅展示首帧以减少视觉干扰。
        if (!animateRotation || reducedMotion || bitmapFrames.size <= 1) {
            activeFrameIdx = 0
            return@LaunchedEffect
        }
        while (true) {
            delay(720L)
            activeFrameIdx = (activeFrameIdx + 1) % bitmapFrames.size
        }
    }

    val activeFrame = bitmapFrames.getOrNull(activeFrameIdx.coerceIn(0, (bitmapFrames.size - 1).coerceAtLeast(0)))
    val activeBitmap = activeFrame?.imageBitmap
    val isVideo = extendedDataType == ExtendedDataType.VIDEOS || activeFrame?.isVideo == true

    // 保持外层容器、描边与视频角标持续挂载，仅在内部对缩略图帧与占位图标执行平滑淡入淡出。
    Box(
        modifier = Modifier
            .size(size)
            .clip(avatarShape)
            .border(borderWidth, borderColor, avatarShape)
    ) {
        Crossfade(
            targetState = activeBitmap,
            animationSpec = MotionTokens.floatSpec(durationMillis = 260, reducedMotion = reducedMotion),
            label = "extQueueAvatarFrame"
        ) { bitmap ->
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = contentDescription,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                val spec = remember(extendedDataType) { ExtendedAnimationVisualProvider.visualSpec(extendedDataType) }
                val primary = Color(spec.primaryColor)
                val secondary = Color(spec.secondaryColor)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            brush = Brush.linearGradient(
                                colors = listOf(primary, secondary)
                            )
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = extendedDataRoundedIcon(extendedDataType),
                        contentDescription = contentDescription,
                        tint = Color.White,
                        modifier = Modifier.size(size * 0.56f)
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = isVideo,
            enter = MotionTokens.badgePopEnter(reducedMotion = reducedMotion),
            exit = MotionTokens.badgePopExit(reducedMotion = reducedMotion),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(2.dp)
        ) {
            // 视频缩略图与图标右下角统一叠加高对比度圆形播放角标。
            Box(
                modifier = Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(Color(0xD91A1C22))
                    .border(1.dp, Color.White.copy(alpha = 0.9f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = "视频",
                    tint = Color.White,
                    modifier = Modifier.size(11.dp)
                )
            }
        }
    }
}

/**
 * 为每种 [ExtendedDataType] 映射专属的 Material Rounded 矢量卡通图标。
 *
 * @param type 扩展数据类型枚举。
 * @return 对应的圆角矢量图标。
 */
internal fun extendedDataRoundedIcon(type: ExtendedDataType): ImageVector = when (type) {
    ExtendedDataType.CONTACTS -> Icons.Rounded.Contacts
    ExtendedDataType.SMS -> Icons.Rounded.Sms
    ExtendedDataType.CALL_LOGS -> Icons.Rounded.Call
    ExtendedDataType.WIFI_CONFIG -> Icons.Rounded.Wifi
    ExtendedDataType.LAUNCHER_LAYOUT -> Icons.Rounded.GridView
    ExtendedDataType.NOTES -> Icons.Rounded.Description
    ExtendedDataType.RECORDINGS -> Icons.Rounded.Mic
    ExtendedDataType.FILES -> Icons.Rounded.Folder
    ExtendedDataType.PHOTOS -> Icons.Rounded.PhotoLibrary
    ExtendedDataType.VIDEOS -> Icons.Rounded.VideoLibrary
    @Suppress("DEPRECATION")
    ExtendedDataType.PHOTOS_VIDEOS -> Icons.Rounded.PermMedia
}

/**
 * 构造三大进度舞台右下角「跳过动画」悬浮胶囊的统一进场转场（淡入 + 轻微弹入 + 底部上滑）。
 *
 * @param reducedMotion 是否开启减弱动效；开启时直接跳过动画。
 * @return 悬浮胶囊使用的 [EnterTransition]。
 */
internal fun stageSkipChipEnter(reducedMotion: Boolean): EnterTransition = if (reducedMotion) {
    EnterTransition.None
} else {
    fadeIn(tween(MotionTokens.DURATION_STANDARD, easing = MotionTokens.SmoothMd3Easing)) +
        scaleIn(animationSpec = MotionTokens.BouncyBadgeSpring, initialScale = 0.85f) +
        slideInVertically(
            animationSpec = tween(MotionTokens.DURATION_STANDARD, easing = MotionTokens.EmphasizedEasing),
            initialOffsetY = { it / 2 }
        )
}

/**
 * 构造三大进度舞台右下角「跳过动画」悬浮胶囊的统一退场转场（淡出 + 轻微缩小 + 向下滑出）。
 *
 * @param reducedMotion 是否开启减弱动效；开启时直接跳过动画。
 * @return 悬浮胶囊使用的 [ExitTransition]。
 */
internal fun stageSkipChipExit(reducedMotion: Boolean): ExitTransition = if (reducedMotion) {
    ExitTransition.None
} else {
    fadeOut(tween(MotionTokens.DURATION_FAST, easing = MotionTokens.SmoothMd3Easing)) +
        scaleOut(tween(MotionTokens.DURATION_FAST, easing = MotionTokens.SmoothMd3Easing), targetScale = 0.9f) +
        slideOutVertically(
            animationSpec = tween(MotionTokens.DURATION_FAST, easing = MotionTokens.SmoothMd3Easing),
            targetOffsetY = { it / 2 }
        )
}

/**
 * 舞台底部实时统计单列文本（标题淡入淡出，数值垂直滚动过渡）。
 *
 * @param label 指标标题。
 * @param value 指标数值。
 */
@Composable
private fun StageMetricColumn(
    label: String,
    value: String,
    animateValue: Boolean = true
) {
    val reducedMotion = rememberReducedMotionEnabled()
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        AnimatedContent(
            targetState = label,
            transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion = reducedMotion) },
            contentAlignment = Alignment.Center,
            label = "stageMetricLabel"
        ) { text ->
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
            )
        }
        if (animateValue) {
            AnimatedContent(
                targetState = value,
                transitionSpec = {
                    MotionTokens.metricTickerSpec(
                        forward = true,
                        reducedMotion = reducedMotion
                    ).using(SizeTransform(clip = false))
                },
                contentAlignment = Alignment.Center,
                label = "stageMetricValue"
            ) { text ->
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.ExtraBold
                    )
                )
            }
        } else {
            Text(
                text = value,
                style = MaterialTheme.typography.labelLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.ExtraBold
                )
            )
        }
    }
}

/**
 * 展示备份容量进度，并让已处理与总容量各自按数位滚动。
 *
 * @param label 容量指标标题。
 * @param processedBytes 当前已处理字节数。
 * @param totalBytes 本次任务总字节数。
 */
@Composable
private fun StageCapacityMetricColumn(
    label: String,
    processedBytes: Long,
    totalBytes: Long
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
        )
        RollingCapacityPair(processedBytes, totalBytes)
    }
}
