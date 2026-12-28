package io.cratebackup.app.ui.screens

import android.content.Intent
import android.graphics.Bitmap
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.RestoreStage
import io.cratebackup.app.extended.ExtendedAnimationVisualProvider
import io.cratebackup.app.ui.animation.ChoreographyItem
import io.cratebackup.app.ui.animation.ChoreographyVisualFrame
import io.cratebackup.app.ui.animation.BackupStageCanvas
import io.cratebackup.app.ui.animation.ChoreographyDirection
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.RollingCapacityPair
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import io.cratebackup.app.viewmodel.CrateBackupUiState
import java.util.IdentityHashMap

/**
 * 用单队列 2.5D 舞台依次演示纸箱入场、拆箱重建和空箱回收。
 *
 * 屏幕按归档 ID 消费并发批次快照，视觉队列独立推进。取消和未处理项直接收尾，
 * 失败明细及待确认安装状态仍以 ViewModel 的结果为准。缩略图复用内存缓存，
 * 系统减弱动效时切换静态画面，离开页面后由 Compose 停止帧循环。
 *
 * @param uiState 恢复批次、归档队列和缩略图偏好的当前快照。
 * @param onCancelRestore 取消正在进行的恢复任务回调。
 * @param onFinishGoHome 恢复结束返回首页回调。
 * @param onFinishBackToVault 恢复结束返回纸箱仓库回调。
 */
@Composable
fun RestoreProgressStageScreen(
    uiState: CrateBackupUiState,
    onCancelRestore: () -> Unit,
    onFinishGoHome: () -> Unit,
    onFinishBackToVault: () -> Unit
) {
    val context = LocalContext.current
    val restore = uiState.restoreState
    val semantics = LocalCrateSemanticColors.current
    val scheme = MaterialTheme.colorScheme
    val showMediaThumbnails = uiState.settings.showMediaThumbnailsInAnimation
    val reducedMotion = rememberReducedMotionEnabled()

    // 优先使用启动时固化的队列快照（含单项恢复），避免恢复期间勾选状态变动引起队列抖动。
    val selectedArchives = remember(uiState.archives, uiState.selectedRestoreIds) {
        uiState.archives.filter { it.id in uiState.selectedRestoreIds }
    }
    val batchArchives = when {
        restore.batchArchives.isNotEmpty() -> restore.batchArchives
        selectedArchives.isNotEmpty() -> selectedArchives
        else -> remember(restore.currentArchive?.id) { listOfNotNull(restore.currentArchive) }
    }

    val isEngineFinished = restore.isEngineFinished || (
        !restore.isRunning && (restore.stage == RestoreStage.SUCCESS || restore.stage == RestoreStage.FAILED)
        )
    val totalCount = batchArchives.size.coerceAtLeast(restore.totalCount)
    val awaitingInstallerCount = restore.awaitingInstallerIds.size
    val succeededIds = remember(restore.completedIds, restore.awaitingInstallerIds) {
        restore.completedIds - restore.awaitingInstallerIds
    }
    val succeededCount = succeededIds.size
    val failedCount = restore.failedIds.size

    // 严格区分取消结束、全部成功、部分失败、全失败与未完成，杜绝取消或失败场景被误判为成功。
    val isCancelledEnd = isEngineFinished && (
        restore.isCancelling ||
            restore.message.contains("已取消") ||
            (restore.stage == RestoreStage.FAILED && failedCount == 0 && succeededCount < totalCount)
        )
    val allSucceeded = isEngineFinished &&
        !isCancelledEnd &&
        restore.stage == RestoreStage.SUCCESS &&
        failedCount == 0 &&
        totalCount > 0 &&
        succeededCount >= totalCount
    val hasUnfinished = isEngineFinished && (restore.completedIds.size + failedCount) < totalCount

    // 仅保留仍在运行且尚未进入终态集合的归档进度，确保乱序完成与取消后立即退出活跃态。
    val activeFractions = remember(
        isEngineFinished,
        restore.activeFractions,
        restore.completedIds,
        restore.failedIds
    ) {
        if (isEngineFinished) {
            emptyMap()
        } else {
            restore.activeFractions.filterKeys { id ->
                id !in restore.completedIds && id !in restore.failedIds
            }
        }
    }
    val runningCount = activeFractions.size

    val smsRestoreCompleted = remember(batchArchives, restore.completedIds) {
        batchArchives.any { archive ->
            archive.id in restore.completedIds && resolveArchiveExtendedType(archive) == ExtendedDataType.SMS
        }
    }

    // 复用已转换的 ImageBitmap 缓存并按当前存活位图裁剪，避免多并发媒体解包期间重复包装位图。
    val imageBitmapCache = remember { IdentityHashMap<Bitmap, ImageBitmap>() }
    val visualFrameCache = remember(restore.extendedVisualFrames, showMediaThumbnails) {
        if (!showMediaThumbnails) {
            imageBitmapCache.clear()
        } else {
            val aliveBitmaps = HashSet<Bitmap>()
            restore.extendedVisualFrames.values.forEach { list ->
                list.forEach { frame -> frame.blurredBitmap?.let { aliveBitmaps.add(it) } }
            }
            imageBitmapCache.keys.retainAll(aliveBitmaps)
        }
        restore.extendedVisualFrames.mapValues { (_, frames) ->
            convertExtendedVisualFrames(
                frames = frames,
                showThumbnails = showMediaThumbnails,
                bitmapCache = imageBitmapCache
            )
        }
    }

    val choreographyItems = remember(batchArchives, visualFrameCache) {
        batchArchives.map { archive ->
            val extType = resolveArchiveExtendedType(archive)
            val frames = visualFrameCache[archive.id].orEmpty()
            val resolvedGrid = when {
                archive.iconPixelGrid.size >= 16 -> archive.iconPixelGrid
                extType != null -> ExtendedAnimationVisualProvider.defaultPixelGrid(extType)
                else -> archive.iconPixelGrid
            }
            val resolvedAccents = if (extType != null) {
                ExtendedAnimationVisualProvider.defaultAccentColors(extType)
            } else {
                emptyList()
            }
            val isVideo = extType == ExtendedDataType.VIDEOS || frames.any { it.isVideo }
            ChoreographyItem(
                key = archive.id,
                label = archive.appName,
                iconPixelGrid = resolvedGrid,
                accentColors = resolvedAccents,
                extendedDataType = extType,
                isVideo = isVideo,
                visualFrames = frames
            )
        }
    }

    var skipAnimation by remember(restore.isRunning) { mutableStateOf(false) }
    var isVisuallyFinished by remember { mutableStateOf(false) }
    var visualActiveId by remember { mutableStateOf<String?>(null) }
    var showFailureDetailsDialog by remember { mutableStateOf(false) }
    var lastNonZeroFailedCount by remember { mutableIntStateOf(0) }
    var lastNonBlankMessage by remember { mutableStateOf(restore.message) }

    val carouselState = rememberLazyListState()
    val activeId = restore.currentArchive?.id?.takeIf { it in activeFractions }
        ?: activeFractions.keys.firstOrNull()
    val highlightId = visualActiveId ?: activeId
    val visualFraction = highlightId?.let { activeFractions[it] } ?: 0f

    // 保留退场前最后一次有效失败计数与状态文案，避免收起动画期间闪现 0 或空白。
    LaunchedEffect(failedCount) {
        if (failedCount > 0) {
            lastNonZeroFailedCount = failedCount
        }
    }
    LaunchedEffect(restore.message) {
        if (restore.message.isNotBlank()) {
            lastNonBlankMessage = restore.message
        }
    }

    // 队列跟随当前画面中的归档；系统禁用动画时直接跳转。
    LaunchedEffect(highlightId, batchArchives.size) {
        val targetId = highlightId ?: return@LaunchedEffect
        val idx = batchArchives.indexOfFirst { it.id == targetId }
        if (idx >= 0) {
            if (reducedMotion) carouselState.scrollToItem(idx) else carouselState.animateScrollToItem(idx)
        }
    }

    if (showFailureDetailsDialog) {
        RestoreFailureDetailDialog(
            batchArchives = batchArchives,
            failedIds = restore.failedIds,
            onDismiss = { showFailureDetailsDialog = false }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background)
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
                IconButton(onClick = onFinishBackToVault) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "返回仓库",
                        tint = scheme.onBackground
                    )
                }
                val titleText = when {
                    !isEngineFinished && restore.isCancelling -> "正在取消恢复"
                    !isEngineFinished -> "正在拆箱恢复"
                    isCancelledEnd -> "恢复已取消"
                    allSucceeded -> "恢复全部完成"
                    isEngineFinished && awaitingInstallerCount > 0 && failedCount == 0 && !hasUnfinished -> "待确认安装"
                    failedCount > 0 && succeededCount > 0 -> "部分归档恢复失败"
                    failedCount > 0 || restore.stage == RestoreStage.FAILED -> "恢复失败"
                    hasUnfinished -> "恢复未全部完成"
                    else -> "拆箱恢复舞台"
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
                    label = "restoreStageTitle"
                ) { text ->
                    Text(
                        text = text,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Black),
                        color = scheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            val headerChipText = when {
                awaitingInstallerCount > 0 && failedCount == 0 ->
                    "已恢复 $succeededCount · 待安装 $awaitingInstallerCount"
                failedCount > 0 -> "已恢复 $succeededCount/$totalCount · 失败 $failedCount"
                !isEngineFinished && runningCount > 0 -> "并发 $runningCount · $succeededCount/$totalCount"
                else -> "已恢复 $succeededCount/$totalCount"
            }
            AnimatedContent(
                targetState = headerChipText,
                transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion = reducedMotion) },
                contentAlignment = Alignment.CenterEnd,
                label = "restoreUnboxedChip"
            ) { text ->
                CartoonChip(
                    text = text,
                    icon = if (failedCount > 0) Icons.Rounded.ErrorOutline else null,
                    containerColor = if (failedCount > 0) {
                        scheme.errorContainer
                    } else {
                        semantics.successContainer
                    },
                    contentColor = if (failedCount > 0) {
                        scheme.onErrorContainer
                    } else {
                        semantics.onSuccessContainer
                    },
                    onClick = if (failedCount > 0) ({ showFailureDetailsDialog = true }) else null
                )
            }
        }

        // 顶部固定队列仅为当前视觉项播放扫频，并发工作项各自保留进度数字。
        if (batchArchives.isNotEmpty()) {
            LazyRow(
                state = carouselState,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(108.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp)
            ) {
                items(
                    items = batchArchives,
                    key = { it.id }
                ) { archive ->
                    val isDone = archive.id in restore.completedIds
                    val isFailed = archive.id in restore.failedIds
                    val itemProgress = activeFractions[archive.id]
                    val awaitingInstaller = archive.id in restore.awaitingInstallerIds
                    val isCurrent = !isVisuallyFinished && !isCancelledEnd && highlightId == archive.id
                    val progressPercent = itemProgress?.let { (it.coerceIn(0f, 1f) * 100f).toInt() } ?: -1

                    RestoreQueueCard(
                        archive = archive,
                        visualFrames = visualFrameCache[archive.id].orEmpty(),
                        showMediaThumbnails = showMediaThumbnails,
                        isCurrent = isCurrent,
                        progressPercent = progressPercent,
                        reducedMotion = reducedMotion,
                        isCompleted = isDone && archive.id !in restore.awaitingInstallerIds,
                        awaitingInstaller = awaitingInstaller,
                        isFailed = isFailed,
                        isBatchFinished = isEngineFinished,
                        isCancelledEnd = isCancelledEnd
                    )
                }
            }
        }

        // 中央单纸箱按批次顺序播放，后台各工作项继续并发执行。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            BackupStageCanvas(
                direction = ChoreographyDirection.RESTORE,
                items = choreographyItems,
                completedKeys = succeededIds,
                failedKeys = restore.failedIds.keys,
                neutralTerminalKeys = restore.awaitingInstallerIds,
                liveChunkIndex = (visualFraction.coerceIn(0f, 1f) * 64).toInt(),
                liveActiveKey = highlightId,
                isEngineFinished = isEngineFinished,
                skipAnimation = skipAnimation || isCancelledEnd || hasUnfinished,
                showBatchResult = allSucceeded,
                statusMessage = restore.message,
                onVisualStateChanged = { key, _, done ->
                    visualActiveId = key
                    isVisuallyFinished = done
                },
                modifier = Modifier.fillMaxSize()
            )

            // 浮层属于 Box，显式使用通用动画入口，避免解析到外层 ColumnScope 的重载。
            androidx.compose.animation.AnimatedVisibility(
                visible = isEngineFinished && !isVisuallyFinished && !skipAnimation &&
                    !reducedMotion && !isCancelledEnd && !hasUnfinished,
                enter = stageSkipChipEnter(reducedMotion = reducedMotion),
                exit = stageSkipChipExit(reducedMotion = reducedMotion),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp)
            ) {
                CartoonChip(
                    text = "跳过收尾动画",
                    icon = Icons.Rounded.FastForward,
                    containerColor = CrateColors.AcrylicMint,
                    contentColor = CrateColors.InkOutline,
                    onClick = { skipAnimation = true }
                )
            }
        }

        // 3. 底部实时并发、完成/失败、总进度与操作区。
        val fallbackTotal = remember(batchArchives) {
            batchArchives.sumOf { it.archiveSizeBytes }
        }
        val displayTotal = if (restore.totalBytes > 0L) restore.totalBytes else fallbackTotal
        val displayRestored = when {
            restore.bytesRestored > 0L -> restore.bytesRestored
            allSucceeded -> displayTotal
            else -> 0L
        }
        val overallProgress = when {
            allSucceeded -> 1f
            else -> restore.progressFraction.coerceIn(0f, 1f)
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
                    RestoreStatColumn(
                        label = if (isEngineFinished) "失败数" else "并发恢复",
                        value = if (isEngineFinished) "$failedCount" else "$runningCount 项"
                    )
                    RestoreStatColumn(
                        label = "恢复进度",
                        value = if (failedCount > 0) {
                            "$succeededCount/$totalCount (失败$failedCount)"
                        } else {
                            "$succeededCount/$totalCount"
                        }
                    )
                    RestoreCapacityStatColumn(
                        label = "已恢复 / 总计",
                        restoredBytes = displayRestored,
                        totalBytes = displayTotal
                    )
                }

                // 仅在运行中或存在真实进度时展示细进度条，失败或取消绝不强行拉满。
                if (!isEngineFinished || overallProgress > 0f) {
                    LinearProgressIndicator(
                        progress = { overallProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = when {
                            isCancelledEnd -> scheme.outline
                            failedCount > 0 && isEngineFinished -> scheme.error
                            allSucceeded -> CrateColors.StampGreen
                            else -> CrateColors.AcrylicMint
                        },
                        trackColor = scheme.surfaceContainerHigh
                    )
                }

                AnimatedVisibility(
                    visible = restore.message.isNotBlank(),
                    enter = MotionTokens.expandCollapseEnter(reducedMotion = reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion = reducedMotion)
                ) {
                    val displayMessage = restore.message.ifBlank { lastNonBlankMessage }
                    val targetColor = when {
                        allSucceeded -> semantics.onSuccessContainer
                        isCancelledEnd -> scheme.onSurfaceVariant
                        failedCount > 0 || restore.stage == RestoreStage.FAILED -> scheme.error
                        else -> scheme.onSurfaceVariant
                    }
                    val messageColor by animateColorAsState(
                        targetValue = targetColor,
                        animationSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion),
                        label = "restoreStatusColor"
                    )
                    Text(
                        text = displayMessage,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            color = messageColor,
                            fontWeight = if (isEngineFinished) FontWeight.Bold else FontWeight.Normal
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
                    val displayFailedCount = if (failedCount > 0) failedCount else lastNonZeroFailedCount
                    CartoonButton(
                        text = "查看恢复失败明细 ($displayFailedCount)",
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
                    label = "restoreBottomActions"
                ) { finished ->
                    if (!finished) {
                        CartoonButton(
                            text = if (restore.isCancelling) "正在取消剩余恢复…" else "取消剩余恢复",
                            leadingIcon = Icons.Rounded.Close,
                            enabled = !restore.isCancelling,
                            containerColor = if (restore.isCancelling) {
                                scheme.surfaceVariant
                            } else {
                                CrateColors.DangerRed
                            },
                            contentColor = if (restore.isCancelling) {
                                scheme.onSurfaceVariant
                            } else {
                                Color.White
                            },
                            modifier = Modifier.fillMaxWidth(),
                            onClick = onCancelRestore
                        )
                    } else {
                        // 使用 Column 垂直排布操作栏与短信默认应用切换按钮，避免重叠遮挡。
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                    text = "返回仓库",
                                    leadingIcon = Icons.Rounded.Archive,
                                    containerColor = CrateColors.AcrylicMint,
                                    modifier = Modifier.weight(1f),
                                    onClick = onFinishBackToVault
                                )
                            }
                            if (smsRestoreCompleted) {
                                CartoonButton(
                                    text = "切回原短信应用",
                                    leadingIcon = Icons.Rounded.Sms,
                                    containerColor = CrateColors.TapeAmber,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
                                            )
                                        }.onFailure {
                                            Toast.makeText(
                                                context,
                                                "无法打开默认应用设置，请在系统设置中切回原短信应用",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 解析历史归档记录对应的扩展数据类型（兼容 `extendedDataType` 与 `ext.*` 包名前缀兜底）。
 *
 * @param archive 归档记录。
 * @return 若为扩展数据归档返回对应的 [ExtendedDataType]，普通应用归档返回 `null`。
 */
private fun resolveArchiveExtendedType(archive: ArchiveRecord): ExtendedDataType? {
    if (!archive.isExtendedData) return null
    archive.extendedDataType?.let { return it }
    if (archive.packageName.startsWith("ext.")) {
        return ExtendedDataType.fromSerializedNameOrNull(archive.packageName.removePrefix("ext."))
    }
    return null
}

/**
 * 恢复舞台顶部队列中的单个归档卡片（支持普通应用图标、扩展数据专属图标与模糊缩略图轮换、实时单项百分比）。
 *
 * 活跃态的底部到顶部重建扫描光束直接绑定该归档的真实进度比例，避免多并发时为每张卡片运行独立无限帧循环。
 *
 * @param archive 待恢复归档记录。
 * @param visualFrames 该归档解压出媒体后实时采样的视觉帧列表。
 * @param showMediaThumbnails 是否开启「动画显示模糊照片缩略图」开关。
 * @param isCurrent 是否为当前视觉队列聚焦的归档，只有该卡片在允许动效时启动扫频。
 * @param progressPercent 该归档当前整数百分比（`0..100`），非活跃时为 `-1`。
 * @param reducedMotion 系统或用户工坊配置是否关闭动效。
 * @param isCompleted 后端是否已恢复完成。
 * @param awaitingInstaller APK 已移交系统安装器，仍需用户确认。
 * @param isFailed 后端是否恢复失败。
 * @param isBatchFinished 整批恢复是否已结束（用于标注未执行项状态）。
 * @param isCancelledEnd 本次恢复是否因用户取消而终止。
 */
@Composable
private fun RestoreQueueCard(
    archive: ArchiveRecord,
    visualFrames: List<ChoreographyVisualFrame>,
    showMediaThumbnails: Boolean,
    isCurrent: Boolean,
    progressPercent: Int,
    reducedMotion: Boolean,
    isCompleted: Boolean,
    awaitingInstaller: Boolean,
    isFailed: Boolean,
    isBatchFinished: Boolean,
    isCancelledEnd: Boolean
) {
    val colorSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion)
    // 仅在当前拆箱高亮卡片且未开启减弱动效时运行重建扫频，避免静止卡片或无障碍模式下空耗帧调度。
    val beamProgress = if (isCurrent && !reducedMotion) {
        val scanTransition = rememberInfiniteTransition(label = "restoreLaserScan")
        val value by scanTransition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "restoreBeamY"
        )
        value
    } else 0f

    val semantics = LocalCrateSemanticColors.current
    val scheme = MaterialTheme.colorScheme
    // 先解析为四态不透明语义色再做颜色插值，避免中间帧绕过 CartoonCard 的深浅色映射引发闪白。
    val targetBg = when {
        isCurrent -> semantics.successContainer
        isFailed -> scheme.errorContainer
        isCompleted -> semantics.successContainer
        else -> scheme.surfaceContainerLow
    }
    val targetBorderColor = when {
        isCurrent -> CrateColors.StampGreen
        isFailed -> scheme.error
        else -> semantics.borderColor
    }
    val bg by animateColorAsState(
        targetValue = targetBg,
        animationSpec = colorSpec,
        label = "restoreCardBg"
    )
    val borderColor by animateColorAsState(
        targetValue = targetBorderColor,
        animationSpec = colorSpec,
        label = "restoreCardBorder"
    )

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
                    if (isCurrent && !reducedMotion) {
                        val beamY = size.height * (1f - beamProgress)
                        drawRect(
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    CrateColors.AcrylicMint.copy(alpha = 0.45f),
                                    Color.Transparent
                                ),
                                startY = (beamY - 16f).coerceAtLeast(0f),
                                endY = (beamY + 16f).coerceAtMost(size.height)
                            )
                        )
                        drawLine(
                            color = CrateColors.StampGreen,
                            start = Offset(0f, beamY),
                            end = Offset(size.width, beamY),
                            strokeWidth = 3f
                        )
                    }
                }
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                val extType = resolveArchiveExtendedType(archive)
                if (extType != null) {
                    ExtendedQueueVisualAvatar(
                        extendedDataType = extType,
                        contentDescription = archive.appName,
                        visualFrames = visualFrames,
                        showMediaThumbnails = showMediaThumbnails,
                        animateRotation = isCurrent && !reducedMotion,
                        size = 42.dp
                    )
                } else {
                    AppIconImage(
                        packageName = archive.packageName,
                        contentDescription = archive.appName,
                        size = 42.dp
                    )
                }
                Text(
                    text = archive.appName,
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = scheme.onSurface,
                        fontWeight = FontWeight.ExtraBold
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = when {
                        isFailed -> "恢复失败"
                        awaitingInstaller -> "待确认安装"
                        progressPercent >= 0 -> "恢复中 $progressPercent%"
                        isCompleted -> "已恢复"
                        isBatchFinished && isCancelledEnd -> "已取消"
                        isBatchFinished -> "未完成"
                        archive.isExtendedData -> archive.extendedDataType?.label ?: "扩展数据"
                        archive.userId != 0 -> archive.userLabel
                        else -> formatBytes(archive.archiveSizeBytes)
                    },
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = scheme.onSurfaceVariant
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // 拆分为互斥可见性动画，避免完成与失败状态切换退场时徽标颜色闪烁。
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
                        .background(scheme.error)
                        .border(1.5.dp, semantics.borderColor, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = "恢复失败",
                        tint = scheme.onError,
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
                        contentDescription = "已恢复",
                        tint = Color.White,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
        }
    }
}

/**
 * 批量恢复失败明细对话框，按归档 ID 展示每项失败归档的名称与具体错误原因，适配四态主题。
 *
 * @param batchArchives 本批次固定归档队列快照，用于解析可读标题与用户空间标签。
 * @param failedIds 归档 ID 到失败原因的映射。
 * @param onDismiss 关闭对话框回调。
 */
@Composable
private fun RestoreFailureDetailDialog(
    batchArchives: List<ArchiveRecord>,
    failedIds: Map<String, String>,
    onDismiss: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val archiveById = remember(batchArchives) { batchArchives.associateBy { it.id } }
    val failureEntries = remember(failedIds, archiveById) {
        failedIds.entries.map { (id, reason) ->
            val record = archiveById[id]
            val title = record?.appName ?: id
            val subtitle = when {
                record == null -> ""
                record.isExtendedData -> record.extendedDataType?.label ?: "扩展数据"
                record.userId != 0 -> record.userLabel
                else -> record.packageName
            }
            Triple(id, title to subtitle, reason.ifBlank { "恢复未成功，请检查权限或归档完整性" })
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(22.dp),
        containerColor = scheme.surfaceContainerHigh,
        title = {
            Text(
                text = "恢复失败明细 (${failureEntries.size})",
                style = MaterialTheme.typography.titleLarge,
                color = scheme.onSurface
            )
        },
        text = {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
                shape = RoundedCornerShape(14.dp),
                color = scheme.surfaceContainerLow,
                border = if (isMd3) null else BorderStroke(1.dp, semantics.borderColor.copy(alpha = 0.45f))
            ) {
                LazyColumn(
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(
                        items = failureEntries,
                        key = { it.first }
                    ) { (_, labels, reason) ->
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                text = labels.first,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold),
                                color = scheme.onSurface
                            )
                            if (labels.second.isNotBlank()) {
                                Text(
                                    text = labels.second,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant
                                )
                            }
                            Text(
                                text = reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.error
                            )
                            HorizontalDivider(
                                modifier = Modifier.padding(top = 6.dp),
                                color = scheme.outlineVariant.copy(alpha = 0.35f)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            CartoonButton(
                text = "关闭",
                containerColor = CrateColors.KraftPaperSurface,
                shadowOffset = 2.dp,
                onClick = onDismiss
            )
        }
    )
}

/**
 * 恢复舞台底部单列指标展示（数值变化采用垂直滚动过渡）。
 *
 * @param label 指标标题。
 * @param value 指标数值。
 */
@Composable
private fun RestoreStatColumn(
    label: String,
    value: String
) {
    val reducedMotion = rememberReducedMotionEnabled()
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
        )
        AnimatedContent(
            targetState = value,
            transitionSpec = {
                MotionTokens.metricTickerSpec(
                    forward = true,
                    reducedMotion = reducedMotion
                ).using(SizeTransform(clip = false))
            },
            contentAlignment = Alignment.Center,
            label = "restoreStatValue"
        ) { text ->
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.ExtraBold
                )
            )
        }
    }
}

/**
 * 展示恢复容量进度，并让已恢复与任务总容量各自按实际数位滚动。
 *
 * @param label 容量指标标题。
 * @param restoredBytes 当前已恢复字节数。
 * @param totalBytes 本次恢复任务总字节数。
 */
@Composable
private fun RestoreCapacityStatColumn(
    label: String,
    restoredBytes: Long,
    totalBytes: Long
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
        )
        RollingCapacityPair(restoredBytes, totalBytes)
    }
}
