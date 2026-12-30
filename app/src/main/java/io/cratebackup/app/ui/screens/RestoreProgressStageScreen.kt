package io.cratebackup.app.ui.screens

import android.content.Intent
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
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Sms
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.RestoreStage
import io.cratebackup.app.extended.ExtendedAnimationVisualProvider
import io.cratebackup.app.ui.animation.BackupStageCanvas
import io.cratebackup.app.ui.animation.ChoreographyDirection
import io.cratebackup.app.ui.animation.ChoreographyItem
import io.cratebackup.app.ui.animation.ChoreographyVisualFrame
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.RollingCapacityPair
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import io.cratebackup.app.viewmodel.CrateBackupUiState

/**
 * 反向「拆箱与重建」批量恢复 2.5D 连续动画舞台界面。
 *
 * 与打包舞台形成镜像对称：
 * 1. 顶部横向 `LazyRow` 仅展示本次选中的待恢复应用队列，自动滚动至当前视觉恢复应用并闪耀重构光束。
 * 2. 中央全尺寸 2.5D 舞台运行 [ChoreographyDirection.RESTORE] 反向连续编排：
 *    封箱滑入 -> 撕开琥珀胶带并弹开四折耳 -> 厚实 4×4×4 卡通亚克力立方体弹跃至左下角底座 ->
 *    体素切片逐块向上沿抛物线飞入顶部 4×4 图标框重建真实应用图标！
 * 3. 当后端已全部恢复完毕（`restoreState.isEngineFinished`）而视觉编排仍在收尾时，
 *    显示「后台已全部恢复 · 跳过动画」胶囊按钮。
 * 4. 短信恢复成功后提供系统默认短信应用设置入口，方便用户立即切回原短信应用。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onCancelRestore 取消正在进行的批量恢复任务回调。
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
    val showMediaThumbnails = uiState.settings.showMediaThumbnailsInAnimation
    val reducedMotion = rememberReducedMotionEnabled()
    val selectedArchives = remember(uiState.archives, uiState.selectedRestoreIds) {
        uiState.archives.filter { it.id in uiState.selectedRestoreIds }
    }
    val batchArchives = if (selectedArchives.isNotEmpty()) {
        selectedArchives
    } else {
        remember(restore.currentArchive?.id) { listOfNotNull(restore.currentArchive) }
    }
    val smsRestoreCompleted = remember(batchArchives, restore.completedIds) {
        batchArchives.any { archive ->
            archive.id in restore.completedIds && resolveArchiveExtendedType(archive) == ExtendedDataType.SMS
        }
    }

    // 解包出真实媒体后实时将后端采样帧安全转换为 ImageBitmap，供轮播卡片与反向拆箱舞台同步刷新。
    val visualFrameCache = remember(restore.extendedVisualFrames, showMediaThumbnails) {
        restore.extendedVisualFrames.mapValues { (_, frames) ->
            convertExtendedVisualFrames(frames = frames, showThumbnails = showMediaThumbnails)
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

    val isEngineFinished = restore.isEngineFinished || (
        !restore.isRunning && (restore.stage == RestoreStage.SUCCESS || restore.stage == RestoreStage.FAILED)
        )

    var skipAnimation by remember { mutableStateOf(false) }
    var visualActiveId by remember { mutableStateOf<String?>(null) }
    var visualCompletedCount by remember { mutableIntStateOf(0) }
    var isVisuallyFinished by remember { mutableStateOf(false) }
    var lastNonBlankMessage by remember { mutableStateOf(restore.message) }

    val carouselState = rememberLazyListState()
    val highlightId = visualActiveId ?: restore.currentArchive?.id

    // 保留退场前最后一次有效状态文案，避免收起动画期间文本先被清空。
    LaunchedEffect(restore.message) {
        if (restore.message.isNotBlank()) {
            lastNonBlankMessage = restore.message
        }
    }

    LaunchedEffect(highlightId, batchArchives.size) {
        val targetId = highlightId ?: return@LaunchedEffect
        val idx = batchArchives.indexOfFirst { it.id == targetId }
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
                IconButton(onClick = onFinishBackToVault) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "返回仓库",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
                val titleText = when {
                    !isEngineFinished -> "正在拆箱恢复中"
                    restore.stage == RestoreStage.SUCCESS -> "批量恢复已完成"
                    restore.stage == RestoreStage.WAITING_FOR_INSTALLER -> "等待系统安装确认"
                    restore.stage == RestoreStage.PARTIAL -> "恢复完成，部分内容未恢复"
                    restore.stage == RestoreStage.FAILED -> "恢复部分或全部失败"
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
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            val unboxedText = "已拆箱 ${visualCompletedCount.coerceAtMost(batchArchives.size)}/${batchArchives.size}"
            AnimatedContent(
                targetState = unboxedText,
                transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion = reducedMotion) },
                contentAlignment = Alignment.CenterEnd,
                label = "restoreUnboxedChip"
            ) { text ->
                CartoonChip(
                    text = text,
                    containerColor = CrateColors.StampGreenLight,
                    contentColor = CrateColors.StampGreen
                )
            }
        }

        // 1. 顶部本次批量恢复的应用队列轮播。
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
                    val isCurrent = !isVisuallyFinished && highlightId == archive.id
                    val isDone = archive.id in restore.completedIds
                    val isFailed = archive.id in restore.failedIds
                    val isAwaitingInstaller = archive.id in restore.awaitingInstallerIds

                    RestoreQueueCard(
                        archive = archive,
                        visualFrames = visualFrameCache[archive.id].orEmpty(),
                        showMediaThumbnails = showMediaThumbnails,
                        isCurrent = isCurrent,
                        isCompleted = isDone,
                        isFailed = isFailed,
                        isAwaitingInstaller = isAwaitingInstaller
                    )
                }
            }
        }

        // 2. 中央全尺寸反向「拆箱与重建」2.5D 舞台 + 跳过动画胶囊。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            BackupStageCanvas(
                direction = ChoreographyDirection.RESTORE,
                items = choreographyItems,
                completedKeys = restore.completedIds,
                failedKeys = restore.failedIds.keys,
                liveChunkIndex = (restore.progressFraction * 64f).toInt().coerceIn(0, 64),
                liveActiveKey = restore.currentArchive?.id,
                isEngineFinished = isEngineFinished,
                skipAnimation = skipAnimation,
                statusMessage = restore.message,
                onVisualStateChanged = { key, doneCount, done ->
                    visualActiveId = key
                    visualCompletedCount = doneCount
                    isVisuallyFinished = done
                },
                modifier = Modifier.fillMaxSize()
            )

            androidx.compose.animation.AnimatedVisibility(
                visible = isEngineFinished && !isVisuallyFinished && !skipAnimation,
                enter = stageSkipChipEnter(reducedMotion = reducedMotion),
                exit = stageSkipChipExit(reducedMotion = reducedMotion),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp)
            ) {
                CartoonChip(
                    text = "后台已全部恢复 · 跳过动画",
                    icon = Icons.Rounded.FastForward,
                    containerColor = CrateColors.AcrylicMint,
                    contentColor = CrateColors.InkOutline,
                    onClick = { skipAnimation = true }
                )
            }
        }

        // 3. 底部实时恢复进度与操作区。
        val fallbackTotal = remember(batchArchives) {
            batchArchives.sumOf { it.archiveSizeBytes }
        }
        val displayTotal = if (restore.totalBytes > 0L) restore.totalBytes else fallbackTotal
        val displayRestored = when {
            restore.bytesRestored > 0L -> restore.bytesRestored
            isEngineFinished && restore.stage == RestoreStage.SUCCESS -> displayTotal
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
                    RestoreStatColumn(
                        label = "后台完成",
                        value = "${restore.completedIds.size}/${batchArchives.size.coerceAtLeast(restore.totalCount)}"
                    )
                    RestoreStatColumn(
                        label = "失败 / 待装 / 提示",
                        value = "${restore.failedIds.size} / ${restore.awaitingInstallerIds.size} / ${restore.warningIds.size}"
                    )
                    RestoreCapacityStatColumn(
                        label = "已恢复 / 总计",
                        restoredBytes = displayRestored,
                        totalBytes = displayTotal
                    )
                }

                AnimatedVisibility(
                    visible = restore.message.isNotBlank(),
                    enter = MotionTokens.expandCollapseEnter(reducedMotion = reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion = reducedMotion)
                ) {
                    val semantics = LocalCrateSemanticColors.current
                    val displayMessage = restore.message.ifBlank { lastNonBlankMessage }
                    val targetColor = when (restore.stage) {
                        RestoreStage.SUCCESS -> semantics.onSuccessContainer
                        RestoreStage.FAILED -> MaterialTheme.colorScheme.error
                        RestoreStage.PARTIAL, RestoreStage.WAITING_FOR_INSTALLER ->
                            MaterialTheme.colorScheme.tertiary

                        else -> MaterialTheme.colorScheme.onSurfaceVariant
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

                AnimatedContent(
                    targetState = isEngineFinished,
                    transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion = reducedMotion) },
                    label = "restoreBottomActions"
                ) { finished ->
                    if (!finished) {
                        CartoonButton(
                            text = "取消剩余恢复",
                            leadingIcon = Icons.Rounded.Close,
                            containerColor = CrateColors.DangerRed,
                            contentColor = Color.White,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = onCancelRestore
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
                                containerColor = CrateColors.AcrylicMint,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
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
 * 恢复舞台顶部队列中的单个归档卡片（支持普通应用图标、扩展数据专属卡通图标与解压后模糊缩略图轮换）。
 *
 * @param archive 待恢复归档记录。
 * @param visualFrames 该归档解压出媒体后实时采样的视觉帧列表。
 * @param showMediaThumbnails 是否开启「动画显示模糊照片缩略图」开关。
 * @param isCurrent 是否为当前视觉活跃项。
 * @param isCompleted 后端是否已恢复完成。
 * @param isFailed 后端是否恢复失败。
 * @param isAwaitingInstaller 是否已交给系统安装器并等待用户确认。
 */
@Composable
private fun RestoreQueueCard(
    archive: ArchiveRecord,
    visualFrames: List<ChoreographyVisualFrame>,
    showMediaThumbnails: Boolean,
    isCurrent: Boolean,
    isCompleted: Boolean,
    isFailed: Boolean,
    isAwaitingInstaller: Boolean
) {
    val reducedMotion = rememberReducedMotionEnabled()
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
    } else {
        0f
    }

    val semantics = LocalCrateSemanticColors.current
    val scheme = MaterialTheme.colorScheme
    // 先解析为四态不透明语义色再做颜色插值，避免中间帧绕过 CartoonCard 的深浅色映射引发闪白。
    val targetBg = when {
        isCurrent -> semantics.successContainer
        isFailed -> scheme.errorContainer
        isAwaitingInstaller -> scheme.tertiaryContainer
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
                        animateRotation = isCurrent,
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
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.ExtraBold
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = when {
                        archive.isExtendedData -> archive.extendedDataType?.label ?: "扩展数据"
                        archive.userId != 0 -> archive.userLabel
                        else -> formatBytes(archive.archiveSizeBytes)
                    },
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // 拆分为互斥可见性动画，并与打包舞台保持一致补齐失败错误角标。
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
                        contentDescription = "恢复失败",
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
                        contentDescription = "已恢复",
                        tint = Color.White,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
            AnimatedVisibility(
                visible = isAwaitingInstaller && !isFailed,
                enter = MotionTokens.badgePopEnter(reducedMotion = reducedMotion),
                exit = MotionTokens.badgePopExit(reducedMotion = reducedMotion),
                modifier = Modifier.align(Alignment.TopEnd)
            ) {
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(scheme.tertiary)
                        .border(1.5.dp, semantics.borderColor, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Schedule,
                        contentDescription = "等待系统安装确认",
                        tint = scheme.onTertiary,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
        }
    }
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
